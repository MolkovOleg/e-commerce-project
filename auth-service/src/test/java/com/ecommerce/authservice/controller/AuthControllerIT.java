package com.ecommerce.authservice.controller;

import com.ecommerce.authservice.domain.User;
import com.ecommerce.authservice.domain.UserStatus;
import com.ecommerce.authservice.dto.AuthResponse;
import com.ecommerce.authservice.dto.LoginRequest;
import com.ecommerce.authservice.dto.RefreshTokenRequest;
import com.ecommerce.authservice.dto.RegisterRequest;
import com.ecommerce.authservice.dto.RegisterResponse;
import com.ecommerce.authservice.repository.RefreshTokenRepository;
import com.ecommerce.authservice.repository.UserRepository;
import com.ecommerce.authservice.security.JwtService;
import com.ecommerce.common.dto.ErrorResponse;
import com.ecommerce.common.event.UserCreatedEvent;
import com.ecommerce.common.event.UserRolesUpdatedEvent;
import com.ecommerce.common.security.Role;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.redpanda.RedpandaContainer;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AuthControllerIT.ProtectedTestController.class)
@Testcontainers
class AuthControllerIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection
    static RedpandaContainer redpanda =
            new RedpandaContainer("docker.redpanda.com/redpandadata/redpanda:v24.1.8");

    @Autowired
    private WebTestClient webClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private KafkaTemplate<Object, Object> kafkaTemplate;

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.producer.properties.schema.registry.url",
                redpanda::getSchemaRegistryAddress);
        registry.add("spring.kafka.consumer.properties.schema.registry.url",
                redpanda::getSchemaRegistryAddress);
    }

    @BeforeEach
    void setUp() {
        refreshTokenRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    @DisplayName("Полный цикл: регистрация -> событие Kafka -> подтверждение -> login -> refresh -> повтор refresh (400)")
    void shouldCompleteRegisterConfirmLoginAndRefreshFlow() {
        RegisterRequest registerRequest =
                new RegisterRequest("user@example.com", "Password123!");

        RegisterResponse registerResponse = webClient.post()
                .uri("/api/v1/auth/register")
                .bodyValue(registerRequest)
                .exchange()
                .expectStatus().isCreated()
                .expectBody(RegisterResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(registerResponse).isNotNull();
        assertThat(registerResponse.email()).isEqualTo("user@example.com");
        assertThat(registerResponse.status()).isEqualTo(UserStatus.PENDING);

        // Проверяем теперь публикацию в UserCreatedEvent в Redpanda с токеном подтверждения
        UserCreatedEvent publishedEvent = consumerUserCreatedEvent("user@example.com");
        assertThat(publishedEvent.getUserId()).isEqualTo(registerResponse.userId().toString());
        assertThat(publishedEvent.getConfirmationToken()).isNotBlank();

        // До подтверждения email вход должен быть запрещен (403 Forbidden от AuthExceptionHandler)
        webClient.post()
                .uri("/api/v1/auth/login")
                .bodyValue(new LoginRequest("user@example.com", "Password123!"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody(ErrorResponse.class)
                .value(error -> assertThat(error.status()).isEqualTo(403));

        // Подтверждение после регистрации по токену из события в Kafka
        webClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/auth/confirm")
                        .queryParam("token", publishedEvent.getConfirmationToken())
                        .build())
                .exchange()
                .expectStatus().isOk();

        // После подтверждения логин успешен и возвращает access + refresh токены
        AuthResponse loginResponse = webClient.post()
                .uri("/api/v1/auth/login")
                .bodyValue(new LoginRequest("user@example.com", "Password123!"))
                .exchange()
                .expectStatus().isOk()
                .expectBody(AuthResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(loginResponse).isNotNull();
        assertThat(loginResponse.tokenType()).isEqualTo("Bearer");

        assertThat(jwtService.extractEmail(loginResponse.accessToken()))
                .isEqualTo("user@example.com");
        assertThat(jwtService.extractRoles(loginResponse.accessToken()))
                .containsExactly("ROLE_USER");

        // Обновление access-токена по refresh-токену
        AuthResponse refreshed = webClient.post()
                .uri("api/v1/auth/refresh")
                .bodyValue(new RefreshTokenRequest(loginResponse.refreshToken()))
                .exchange()
                .expectStatus().isOk()
                .expectBody(AuthResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(refreshed).isNotNull();
        assertThat(refreshed.refreshToken()).isNotEqualTo(loginResponse.refreshToken());

        // Повторное использование отозванного refresh-токена -> 400 Bad Request
        webClient.post()
                .uri("api/v1/auth/refresh")
                .bodyValue(new RefreshTokenRequest(loginResponse.refreshToken()))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(ErrorResponse.class)
                .value(error -> assertThat(error.status()).isEqualTo(400));
    }

    private UserCreatedEvent consumerUserCreatedEvent(String expectedEmail) {
        Map<String, Object> consumerProps = KafkaTestUtils.consumerProps(
                redpanda.getBootstrapServers(), "test-auth-consumer-" + UUID.randomUUID(), "true");
        consumerProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        consumerProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        consumerProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, KafkaAvroDeserializer.class);
        consumerProps.put("schema.registry.url", redpanda.getSchemaRegistryAddress());
        consumerProps.put("specific.avro.reader", true);

        try (KafkaConsumer<String, UserCreatedEvent> consumer = new KafkaConsumer<>(consumerProps)) {
            consumer.subscribe(List.of("user.created"));
            AtomicReference<UserCreatedEvent> matchedEvent = new AtomicReference<>();

            Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .untilAsserted(() -> {
                        ConsumerRecords<String, UserCreatedEvent> records =
                                consumer.poll(Duration.ofMillis(300));
                        for (ConsumerRecord<String, UserCreatedEvent> record : records) {
                            if (expectedEmail.equals(record.value().getEmail())) {
                                matchedEvent.set(record.value());
                            }
                        }
                        assertThat(matchedEvent.get()).isNotNull();
                    });
            return matchedEvent.get();
        }
    }

    @Test
    @DisplayName("Ошибки валидации DTO и /confirm возвращают 400 Bad Request вместо 403")
    void shouldReturn400OnValidationAndInvalidConfirmRequest() {
        webClient.post()
                .uri("/api/v1/auth/register")
                .bodyValue(new RegisterRequest("bad-email", "123"))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(ErrorResponse.class)
                .value(error -> {
                    assertThat(error.status()).isEqualTo(400);
                    assertThat(error.validationErrors()).containsKeys("email", "password");
                });

        webClient.get()
                .uri("/api/v1/auth/confirm")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(ErrorResponse.class)
                .value(error -> assertThat(error.status()).isEqualTo(400));

        webClient.get()
                .uri("/api/v1/auth/confirm?token=unknown-token")
                .exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    @DisplayName("Неверный пароль -> 401 Unauthorized; заблокированный пользователь (BLOCKED) -> 403 Forbidden")
    void shouldReturn401ForBadCredentialsAnd403ForBlockedUser() {
        RegisterResponse registered = webClient.post()
                .uri("/api/v1/auth/register")
                .bodyValue(new RegisterRequest("bob@example.com", "Password123!"))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(RegisterResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(registered).isNotNull();
        User bob = userRepository.findById(registered.userId()).orElseThrow();
        bob.setStatus(UserStatus.ACTIVE);
        userRepository.save(bob);

        // Неверный пароль -> 401
        webClient.post()
                .uri("/api/v1/auth/login")
                .bodyValue(new LoginRequest("bob@example.com", "WrongPassword!"))
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody(ErrorResponse.class)
                .value(error -> assertThat(error.status()).isEqualTo(401));

        // Блокируем пользователя -> 403
        bob.setStatus(UserStatus.BLOCKED);
        userRepository.save(bob);

        webClient.post()
                .uri("/api/v1/auth/login")
                .bodyValue(new LoginRequest("bob@example.com", "Password123!"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody(ErrorResponse.class)
                .value(error -> assertThat(error.status()).isEqualTo(403));
    }

    @Test
    @DisplayName("8 параллельных регистраций одного email: ровно 1 успешная (201) и 7 конфликтов (409)")
    void shouldAllowOneSuccessAndSevenConflictsOnConcurrentRegistrations() throws Exception {
        int threads = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch readyLatch = new CountDownLatch(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await();
                return webClient.post()
                        .uri("/api/v1/auth/register")
                        .bodyValue(new RegisterRequest("race@example.com", "Password123!"))
                        .exchange()
                        .returnResult(String.class)
                        .getStatus()
                        .value();
            }));
        }

        readyLatch.await();
        startLatch.countDown();

        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> future : futures) {
            statuses.add(future.get());
        }
        executor.shutdown();

        assertThat(statuses.stream().
                filter(status -> status == HttpStatus.CREATED.value())
                .count()).isEqualTo(1);
        assertThat(statuses.stream().
                filter(status -> status == HttpStatus.CONFLICT.value())
                .count()).isEqualTo(7);
    }

    @Test
    @DisplayName("Синхронизация ролей через Kafka: после user.roles-updated новый JWT содержит обновлённые роли")
    void shouldSyncRolesFromKafkaAndIssueUpdatedJwtOnRelogin() throws Exception {
        RegisterResponse registered = webClient.post()
                .uri("/api/v1/auth/register")
                .bodyValue(new RegisterRequest("roles@example.com", "Password123!"))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(RegisterResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(registered).isNotNull();
        User user = userRepository.findById(registered.userId()).orElseThrow();
        user.setStatus(UserStatus.ACTIVE);
        userRepository.save(user);

        UserRolesUpdatedEvent event = UserRolesUpdatedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setUserId(user.getId().toString())
                .setRoles(List.of("ROLE_USER", "ROLE_MANAGER"))
                .setUpdatedAt(Instant.now())
                .build();

        kafkaTemplate.send("user.roles-updated", user.getId().toString(), event).get();

        Awaitility.await()
                .atMost(Duration.ofSeconds(15))
                .untilAsserted(() -> {
                    User updated = userRepository.findById(user.getId()).orElseThrow();
                    assertThat(updated.getRoles()).containsExactlyInAnyOrder(Role.ROLE_USER, Role.ROLE_MANAGER);
                });

        AuthResponse relogin = webClient.post()
                .uri("/api/v1/auth/login")
                .bodyValue(new LoginRequest("roles@example.com", "Password123!"))
                .exchange()
                .expectStatus().isOk()
                .expectBody(AuthResponse.class)
                .returnResult()
                .getResponseBody();


        assertThat(relogin).isNotNull();
        assertThat(jwtService.extractRoles(relogin.accessToken()))
                .containsExactlyInAnyOrder("ROLE_USER", "ROLE_MANAGER");

    }

    @Test
    @DisplayName("JwtAuthFilter: защищённый путь отклоняет запросы без токена/с битым токеном и пускает с валидным JWT")
    void shouldEnforceJwtAuthFilterOnProtectedEndpoint() {
        webClient.get()
                .uri("/api/v1/test-protected")
                .exchange()
                .expectStatus().isForbidden();

        webClient.get()
                .uri("/api/v1/test-protected")
                .header(HttpHeaders.AUTHORIZATION, "Bearer invalid.jwt.token")
                .exchange()
                .expectStatus().isForbidden();

        RegisterResponse registered = webClient.post()
                .uri("/api/v1/auth/register")
                .bodyValue(new RegisterRequest("secured@example.com", "Password123!"))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(RegisterResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(registered).isNotNull();
        User user = userRepository.findById(registered.userId()).orElseThrow();
        user.setStatus(UserStatus.ACTIVE);
        userRepository.save(user);

        AuthResponse auth = webClient.post()
                .uri("/api/v1/auth/login")
                .bodyValue(new LoginRequest("secured@example.com", "Password123!"))
                .exchange()
                .expectStatus().isOk()
                .expectBody(AuthResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(auth).isNotNull();

        webClient.get()
                .uri("/api/v1/test-protected")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + auth.accessToken())
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class).isEqualTo("ok");

        webClient.get()
                .uri("/api/v1/test-admin")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + auth.accessToken())
                .exchange()
                .expectStatus().isForbidden()
                .expectBody(ErrorResponse.class)
                .value(error -> {
                    assertThat(error.status()).isEqualTo(403);
                    assertThat(error.message()).isEqualTo("Access denied");
                });
    }


    @TestConfiguration
    @RestController
    static class ProtectedTestController {

        @GetMapping("/api/v1/test-protected")
        public ResponseEntity<String> ping() {
            return ResponseEntity.ok("ok");
        }

        @PreAuthorize("hasRole('ADMIN')")
        @GetMapping("/api/v1/test-admin")
        public ResponseEntity<String> admin() {
            return ResponseEntity.ok("admin ok");
        }
    }
}
