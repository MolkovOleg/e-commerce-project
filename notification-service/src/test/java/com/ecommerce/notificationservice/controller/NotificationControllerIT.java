package com.ecommerce.notificationservice.controller;

import com.ecommerce.common.event.OrderCreatedEvent;
import com.ecommerce.common.event.OrderStatusChangedEvent;
import com.ecommerce.common.event.UserCreatedEvent;
import com.ecommerce.notificationservice.domain.NotificationLog;
import com.ecommerce.notificationservice.domain.NotificationStatus;
import com.ecommerce.notificationservice.repository.NotificationLogRepository;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.redpanda.RedpandaContainer;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "notification.retry.fixed-delay=9999999",
                "management.health.mail.enabled=false"
        }
)
@Testcontainers
class NotificationControllerIT {

    @Container
    @ServiceConnection
    static MongoDBContainer mongo = new MongoDBContainer("mongo:7.0");

    @Container
    @ServiceConnection
    static RedpandaContainer redpanda =
            new RedpandaContainer("docker.redpanda.com/redpandadata/redpanda:v24.1.8");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @Autowired
    private WebTestClient webClient;

    @Autowired
    private NotificationLogRepository logRepository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private KafkaTemplate<Object, Object> kafkaTemplate;

    @MockBean
    private JavaMailSender mailSender;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", redis::getFirstMappedPort);
        registry.add("spring.kafka.producer.properties.schema.registry.url",
                redpanda::getSchemaRegistryAddress);
        registry.add("spring.kafka.consumer.properties.schema.registry.url",
                redpanda::getSchemaRegistryAddress);
    }

    @BeforeEach
    void setUp() {
        logRepository.deleteAll();
        RedisConnectionFactory connection = redisTemplate.getConnectionFactory();
        if (connection != null) {
            connection.getConnection().serverCommands().flushDb();
        }
    }

    @Test
    @DisplayName("Kafka Consumers -> аудит в MongoDB -> GET /api/v1/notifications возвращает историю")
    void shouldConsumeKafkaEventsAndExposePaginatedNotificationsOverHttp() throws Exception {
        String userId = UUID.randomUUID().toString();
        String orderId = UUID.randomUUID().toString();

        UserCreatedEvent userCreated = UserCreatedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setUserId(userId)
                .setEmail("user@example.com")
                .setRoles(List.of("ROLE_USER"))
                .setConfirmationToken("confirm-xyz")
                .setCreatedAt(Instant.now())
                .build();

        OrderCreatedEvent orderCreated = OrderCreatedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setOrderId(orderId)
                .setUserId(userId)
                .setUserEmail("user@example.com")
                .setTotalAmount("2500.00")
                .setStatus("RESERVED")
                .setItems(Collections.emptyList())
                .setCreatedAt(Instant.now())
                .build();

        OrderStatusChangedEvent statusChanged = OrderStatusChangedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setOrderId(orderId)
                .setUserId(userId)
                .setUserEmail("user@example.com")
                .setOldStatus("RESERVED")
                .setNewStatus("PAID")
                .setReason("Order paid")
                .setUpdatedAt(Instant.now())
                .build();

        kafkaTemplate.send("user.created", userId, userCreated).get();
        kafkaTemplate.send("order.created", orderId, orderCreated).get();
        kafkaTemplate.send("order.status-changed", orderId, statusChanged).get();

        // 1 EMAIL (user.created) + 2 EMAIL/SMS (order.created) + 2 EMAIL/SMS (order.status-changed) = 5 записей
        Awaitility.await()
                .atMost(Duration.ofSeconds(15))
                .untilAsserted(() -> {
                    List<NotificationLog> savedLogs = logRepository.findAll();
                    assertThat(savedLogs).hasSize(5);
                    assertThat(savedLogs)
                            .allSatisfy(entry -> assertThat(entry.getStatus()).isEqualTo(NotificationStatus.SENT));
                });

        verify(mailSender, times(3)).send(any(SimpleMailMessage.class));

        // Запрос без X-User-Id -> 400 Bad Request
        webClient.get()
                .uri("/api/v1/notifications")
                .exchange()
                .expectStatus().isBadRequest();

        // Пагинированная история уведомлений пользователя -> 200 OK
        webClient.get()
                .uri("/api/v1/notifications?page=0&size=10")
                .header("X-User-Id", userId)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.totalElements").isEqualTo(5);

        // Запрос уведомлений не по тому userId
        webClient.get()
                .uri("/api/v1/notifications?page=0&size=10")
                .header("X-User-Id", UUID.randomUUID().toString())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.totalElements").isEqualTo(0);
    }
}
