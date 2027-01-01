package com.ecommerce.userservice.controller;

import com.ecommerce.common.dto.ErrorResponse;
import com.ecommerce.common.event.UserCreatedEvent;
import com.ecommerce.common.event.UserRolesUpdatedEvent;
import com.ecommerce.common.security.Role;
import com.ecommerce.userservice.domain.UserProfile;
import com.ecommerce.userservice.domain.UserProfileStatus;
import com.ecommerce.userservice.dto.AddressRequest;
import com.ecommerce.userservice.dto.AddressResponse;
import com.ecommerce.userservice.dto.UpdateRolesRequest;
import com.ecommerce.userservice.dto.UpdateUserProfileRequest;
import com.ecommerce.userservice.dto.UserProfileResponse;
import com.ecommerce.userservice.repository.ProcessedEventRepository;
import com.ecommerce.userservice.repository.UserAddressRepository;
import com.ecommerce.userservice.repository.UserProfileRepository;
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
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.redpanda.RedpandaContainer;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class UserControllerIT {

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
    private UserProfileRepository userProfileRepository;

    @Autowired
    private UserAddressRepository userAddressRepository;

    @Autowired
    private ProcessedEventRepository processedEventRepository;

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
        userProfileRepository.deleteAll();
        userAddressRepository.deleteAll();
        processedEventRepository.deleteAll();
    }

    @Test
    @DisplayName("Kafka consumer user.created: идемпотентно создаёт профиль и игнорирует повторный eventId")
    void shouldConsumeUserCreatedIdempotentlyFromKafka() throws Exception {
        UUID userId = UUID.randomUUID();
        String eventId = UUID.randomUUID().toString();
        UserCreatedEvent event = UserCreatedEvent.newBuilder()
                .setEventId(eventId)
                .setUserId(userId.toString())
                .setEmail("kafka-user@example.com")
                .setRoles(List.of("ROLE_USER"))
                .setConfirmationToken("confirmation-token")
                .setCreatedAt(Instant.now())
                .build();

        kafkaTemplate.send("user.created", userId.toString(), event).get();

        Awaitility.await()
                .atMost(Duration.ofSeconds(15))
                .untilAsserted(() -> {
                    assertThat(userProfileRepository.findById(userId)).isPresent();
                    assertThat(processedEventRepository.existsById(eventId)).isTrue();
                });

        // Повторная отправка того же события не должна падать и создавать дубликат
        kafkaTemplate.send("user.created", userId.toString(), event).get();

        UserProfile saved = userProfileRepository.findById(userId).orElseThrow();
        assertThat(saved.getEmail()).isEqualTo("kafka-user@example.com");
        assertThat(userProfileRepository.count()).isEqualTo(1);
        assertThat(processedEventRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Защита от IDOR: чужой пользователь получает 403, владелец и ADMIN имеют доступ")
    void shouldProtectProfileAndAddressesFromIDOR() {
        UUID ownerId = saveUserProfile("owner@example.com", Set.of(Role.ROLE_USER)).getId();
        UUID strangerId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();

        // Без заголовка -> 403
        webClient.get()
                .uri("/api/v1/users/{profileId}", ownerId)
                .exchange()
                .expectStatus().isForbidden()
                .expectBody(ErrorResponse.class)
                .value(error -> assertThat(error.status()).isEqualTo(403));

        // Чужой ROLE_USER пытается читать/менять профиль и адреса -> 403
        webClient.get()
                .uri("/api/v1/users/{profileId}", ownerId)
                .header("X-User-Id", strangerId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .exchange()
                .expectStatus().isForbidden();

        webClient.put()
                .uri("/api/v1/users/{profileId}", ownerId)
                .header("X-User-Id", strangerId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .bodyValue(new UpdateUserProfileRequest("Hacker", "User", "+700"))
                .exchange()
                .expectStatus().isForbidden();

        webClient.get()
                .uri("/api/v1/users/{profileId}/addresses", ownerId)
                .header("X-User-Id", strangerId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .exchange()
                .expectStatus().isForbidden();

        webClient.post()
                .uri("/api/v1/users/{profileId}/addresses", ownerId)
                .header("X-User-Id", strangerId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .bodyValue(new AddressRequest(
                                "Russia",
                                "Moscow",
                                "Lenina",
                                "1",
                                "2",
                                "101000",
                                true
                        )
                )
                .exchange()
                .expectStatus().isForbidden();

        webClient.delete()
                .uri("/api/v1/users/{profileId}/addresses/{addressId}", ownerId, UUID.randomUUID())
                .header("X-User-Id", strangerId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .exchange()
                .expectStatus().isForbidden();

        // Владелец и ROLE_ADMIN имеют доступ -> 200
        webClient.get()
                .uri("/api/v1/users/{profileId}", ownerId)
                .header("X-User-Id", ownerId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .exchange()
                .expectStatus().isOk()
                .expectBody(UserProfileResponse.class)
                .value(res -> assertThat(res.email()).isEqualTo("owner@example.com"));

        webClient.get()
                .uri("/api/v1/users/{profileId}", ownerId)
                .header("X-User-Id", adminId.toString())
                .header("X-User-Roles", Role.ROLE_ADMIN.toString())
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("CRUD профиля и адресов доставки, а также 404 при несуществующем ID")
    void shouldUpdateProfileManageAddressesAndReturn404WhenNotFound() {
        UUID userId = saveUserProfile("crud@example.com", Set.of(Role.ROLE_USER)).getId();

        // Обновление профиля
        webClient.put()
                .uri("/api/v1/users/{profileId}", userId)
                .header("X-User-Id", userId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .bodyValue(new UpdateUserProfileRequest(
                        "Ivan",
                        "Petrov",
                        "+79991112233"))
                .exchange()
                .expectStatus().isOk()
                .expectBody(UserProfileResponse.class)
                .value(res -> {
                    assertThat(res.firstName()).isEqualTo("Ivan");
                    assertThat(res.lastName()).isEqualTo("Petrov");
                    assertThat(res.phone()).isEqualTo("+79991112233");
                });

        // Добавление данных адреса -> 201
        AddressResponse createdAddress = webClient.post()
                .uri("/api/v1/users/{profileId}/addresses", userId)
                .header("X-User-Id", userId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .bodyValue(new AddressRequest(
                        "England",
                        "London",
                        "Churchill",
                        "7",
                        "17",
                        "321456",
                        true))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(AddressResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(createdAddress).isNotNull();
        assertThat(createdAddress.city()).isEqualTo("London");

        // Адрес с опциональными полями apartment = null, zipCode = null -> 201 Created
        webClient.post()
                .uri("/api/v1/users/{profileId}/addresses", userId)
                .header("X-User-Id", userId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .bodyValue(new AddressRequest(
                        "Russia",
                        "Moscow",
                        "Tverskaya",
                        "1",
                        null,
                        null,
                        false
                ))
                .exchange()
                .expectStatus().isCreated();


        // Получение списка адресов
        webClient.get()
                .uri("/api/v1/users/{profileId}/addresses", userId)
                .header("X-User-Id", userId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .exchange()
                .expectStatus().isOk()
                .expectBodyList(AddressResponse.class)
                .value(addresses -> {
                    assertThat(addresses).hasSize(2);
                    assertThat(addresses.getFirst().id()).isEqualTo(createdAddress.id());
                });

        // Удаление адреса -> 204
        webClient.delete()
                .uri("/api/v1/users/{profileId}/addresses/{addressId}", userId, createdAddress.id())
                .header("X-User-Id", userId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .exchange()
                .expectStatus().isNoContent();

        // Повторное удаление несуществующего адреса -> 404
        webClient.delete()
                .uri("/api/v1/users/{profileId}/addresses/{addressId}", userId, createdAddress.id())
                .header("X-User-Id", userId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .exchange()
                .expectStatus().isNotFound();

        // Запрос на несуществующий профиль админом -> 404
        webClient.get()
                .uri("/api/v1/users/{profileId}", UUID.randomUUID())
                .header("X-User-Roles", Role.ROLE_ADMIN.toString())
                .exchange()
                .expectStatus().isNotFound();
    }

    @Test
    @DisplayName("RBAC и валидация PATCH /roles: ROLE_USER -> 403, ROLE_GOD -> 400, null -> 400, ROLE_ADMIN -> 200 + Kafka")
    void shouldEnforceRbacValidationAndPublishKafkaOnUpdateRoles() {
        UUID userId = saveUserProfile("rbac@example.com", Set.of(Role.ROLE_USER)).getId();

        // Пользователь не может сам себе выдать роль
        webClient.patch()
                .uri("/api/v1/users/{profileId}/roles", userId)
                .header("X-User-Id", userId.toString())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .bodyValue(new UpdateRolesRequest(Set.of(Role.ROLE_USER, Role.ROLE_ADMIN)))
                .exchange()
                .expectStatus().isForbidden();

        // Несуществующая роль ROLE_GOD -> 400 Bad Request
        webClient.patch()
                .uri("/api/v1/users/{profileId}/roles", userId)
                .header("X-User-Roles", Role.ROLE_ADMIN.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"roles\": [\"ROLE_GOD\"]}")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(ErrorResponse.class)
                .value(error -> assertThat(error.status()).isEqualTo(400));

        webClient.patch()
                .uri("/api/v1/users/{profileId}/roles", userId)
                .header("X-User-Roles", Role.ROLE_ADMIN.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"roles\": [null]}")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(ErrorResponse.class)
                .value(error -> assertThat(error.status()).isEqualTo(400));

        // Пустой набор ролей -> 400 Bean Validation
        webClient.patch()
                .uri("/api/v1/users/{profileId}/roles", userId)
                .header("X-User-Roles", Role.ROLE_ADMIN.toString())
                .bodyValue(new UpdateRolesRequest(Set.of()))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(ErrorResponse.class)
                .value(error -> {
                    assertThat(error.status()).isEqualTo(400);
                    assertThat(error.validationErrors()).containsKey("roles");
                });

        // Валидное обновление от ROLE_ADMIN -> 200 + UserRolesUpdatedEvent в Redpanda
        webClient.patch()
                .uri("/api/v1/users/{profileId}/roles", userId)
                .header("X-User-Roles", Role.ROLE_ADMIN.toString())
                .bodyValue(new UpdateRolesRequest(Set.of(Role.ROLE_USER, Role.ROLE_MANAGER)))
                .exchange()
                .expectStatus().isOk()
                .expectBody(UserProfileResponse.class)
                .value(res -> assertThat(res.roles())
                        .containsExactlyInAnyOrder(Role.ROLE_USER, Role.ROLE_MANAGER));

        UserRolesUpdatedEvent publishedEvent = consumeRolesUpdatedEvent(userId.toString());
        assertThat(publishedEvent.getRoles()).containsExactlyInAnyOrder(
                Role.ROLE_USER.toString(), Role.ROLE_MANAGER.toString());
    }

    private UserRolesUpdatedEvent consumeRolesUpdatedEvent(String expectedUserId) {
        Map<String, Object> consumerProps = KafkaTestUtils.consumerProps(
                redpanda.getBootstrapServers(),
                "test-user-consumer-" + UUID.randomUUID(), "true");
        consumerProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        consumerProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        consumerProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, KafkaAvroDeserializer.class);
        consumerProps.put("schema.registry.url", redpanda.getSchemaRegistryAddress());
        consumerProps.put("specific.avro.reader", true);

        try (KafkaConsumer<String, UserRolesUpdatedEvent> consumer = new KafkaConsumer<>(consumerProps)) {
            consumer.subscribe(List.of("user.roles-updated"));
            AtomicReference<UserRolesUpdatedEvent> matchedEvent = new AtomicReference<>();

            Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .untilAsserted(() -> {
                        ConsumerRecords<String, UserRolesUpdatedEvent> records =
                                consumer.poll(Duration.ofMillis(300));
                        for (ConsumerRecord<String, UserRolesUpdatedEvent> record : records) {
                            if (expectedUserId.equals(record.value().getUserId())) {
                                matchedEvent.set(record.value());
                            }
                        }
                        assertThat(matchedEvent.get()).isNotNull();
                    });
            return matchedEvent.get();
        }

    }

    private UserProfile saveUserProfile(String email, Set<Role> roles) {
        UserProfile profile = UserProfile.builder()
                .id(UUID.randomUUID())
                .email(email)
                .status(UserProfileStatus.ACTIVE)
                .roles(roles)
                .build();
        return userProfileRepository.save(profile);
    }
}
