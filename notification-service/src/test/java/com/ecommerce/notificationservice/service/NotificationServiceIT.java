package com.ecommerce.notificationservice.service;

import com.ecommerce.common.event.OrderCreatedEvent;
import com.ecommerce.common.event.OrderStatusChangedEvent;
import com.ecommerce.common.event.UserCreatedEvent;
import com.ecommerce.notificationservice.domain.NotificationChannel;
import com.ecommerce.notificationservice.domain.NotificationLog;
import com.ecommerce.notificationservice.domain.NotificationStatus;
import com.ecommerce.notificationservice.domain.NotificationType;
import com.ecommerce.notificationservice.dto.NotificationResponse;
import com.ecommerce.notificationservice.repository.NotificationLogRepository;
import com.ecommerce.notificationservice.scheduler.DeferredNotificationScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "notification.retry.fixed-delay=9999999",
        "management.health.mail.enabled=false"
})
@Testcontainers
class NotificationServiceIT {

    @Container
    @ServiceConnection
    static MongoDBContainer mongo = new MongoDBContainer("mongo:7.0");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);
    @Autowired
    private NotificationService notificationService;
    @Autowired
    private NotificationLogRepository logRepository;
    @Autowired
    private StringRedisTemplate redisTemplate;
    @Autowired
    private DeferredNotificationScheduler scheduler;
    @MockBean
    private JavaMailSender mailSender;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", redis::getFirstMappedPort);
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
    @DisplayName("Обработка OrderCreatedEvent: отправка по каналам EMAIL и SMS, аудит SENT в MongoDB")
    void processedOrderCreatedShouldSendNotificationsAndAuditToMongo() {
        String eventId = UUID.randomUUID().toString();
        String orderId = UUID.randomUUID().toString();
        String userId = "user-order-1";

        OrderCreatedEvent event = OrderCreatedEvent.newBuilder()
                .setEventId(eventId)
                .setOrderId(orderId)
                .setUserId(userId)
                .setUserEmail("buyer@example.com")
                .setTotalAmount("4500.00")
                .setStatus("RESERVED")
                .setItems(Collections.emptyList())
                .setCreatedAt(Instant.now())
                .build();

        notificationService.processOrderCreated(event);

        // Проверяем сохранение записей аудита в MongoDB
        List<NotificationLog> logs = logRepository.findAll();
        assertThat(logs).hasSize(2);

        NotificationLog emailLog = logs.stream()
                .filter(l -> l.getChannel() == NotificationChannel.EMAIL)
                .findFirst()
                .orElseThrow();
        assertThat(emailLog.getRecipientEmail()).isEqualTo("buyer@example.com");
        assertThat(emailLog.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(emailLog.getSubject()).contains(orderId);
        assertThat(emailLog.getBody()).contains("4500.00");
        verify(mailSender).send(any(SimpleMailMessage.class));

        NotificationLog smsLog = logs.stream()
                .filter(l -> l.getChannel() == NotificationChannel.SMS)
                .findFirst()
                .orElseThrow();
        assertThat(smsLog.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(smsLog.getBody()).contains(orderId);
    }

    @Test
    @DisplayName("Идемпотентность: дублирующее событие игнорируется и не сохраняет дубликаты в Mongo")
    void processOrderCreatedShouldBeIdempotentOnDuplicateEvents() {
        String eventId = UUID.randomUUID().toString();
        String orderId = UUID.randomUUID().toString();
        String userId = "user-idempotent";

        OrderCreatedEvent event = OrderCreatedEvent.newBuilder()
                .setEventId(eventId)
                .setOrderId(orderId)
                .setUserId(userId)
                .setTotalAmount("1200.00")
                .setStatus("RESERVED")
                .setItems(Collections.emptyList())
                .setCreatedAt(Instant.now())
                .build();

        // Первый вызов
        notificationService.processOrderCreated(event);
        assertThat(logRepository.findAll()).hasSize(2);

        // Повторный вызов того же самого события
        notificationService.processOrderCreated(event);
        // Количество записей не должно увеличиться
        assertThat(logRepository.findAll()).hasSize(2);
    }

    @Test
    @DisplayName("Rate Limiter: изоляция каналов, сохранение контента при RATE_LIMITED и доотправка шедулером")
    void leakyBucketRateLimiterShouldIsolateChannelsAndRetryDeferredNotifications() {
        String userId = "spammer-user";

        for (int i = 1; i <= 6; i++) {
            OrderStatusChangedEvent event = OrderStatusChangedEvent.newBuilder()
                    .setEventId(UUID.randomUUID().toString())
                    .setOrderId(UUID.randomUUID().toString())
                    .setUserId(userId)
                    .setUserEmail("spammer@example.com")
                    .setOldStatus("NEW")
                    .setNewStatus("CANCELLED")
                    .setReason("Status update #" + i)
                    .setUpdatedAt(Instant.now())
                    .build();

            notificationService.processOrderStatusChanged(event);
        }

        // 6 событий * 2 канала = 12 записей; по каждому каналу 5 SENT и 1 RATE_LIMITED
        List<NotificationLog> logs = logRepository.findAll();
        assertThat(logs).hasSize(12);

        List<NotificationLog> rateLimitedLogs = logs.stream()
                .filter(l -> l.getStatus() == NotificationStatus.RATE_LIMITED)
                .toList();
        assertThat(rateLimitedLogs).hasSize(2);
        assertThat(rateLimitedLogs)
                .extracting(NotificationLog::getChannel)
                .containsExactlyInAnyOrder(NotificationChannel.EMAIL, NotificationChannel.SMS);

        NotificationLog rateLimitedEmail = rateLimitedLogs.stream()
                .filter(l -> l.getChannel() == NotificationChannel.EMAIL)
                .findFirst()
                .orElseThrow();
        assertThat(rateLimitedEmail.getRecipientEmail()).isEqualTo("spammer@example.com");
        assertThat(rateLimitedEmail.getSubject()).isNotBlank();
        assertThat(rateLimitedEmail.getBody()).contains("Status update #6");

        verify(mailSender, times(5)).send(any(SimpleMailMessage.class));

        // Имитируем утечку корзин Leaky Bucket без Thread.sleep и запускаем доотправку
        redisTemplate.delete(List.of(
                "rate_limit:notif:" + userId + ":EMAIL",
                "rate_limit:notif:" + userId + ":SMS"
        ));
        scheduler.retryDeferredNotifications();

        List<NotificationLog> afterRetryLogs = logRepository.findAll();
        assertThat(afterRetryLogs)
                .allSatisfy(entry -> {
                    assertThat(entry.getStatus()).isEqualTo(NotificationStatus.SENT);
                    assertThat(entry.getErrorMessage()).isNull();
                });

        verify(mailSender, times(6)).send(any(SimpleMailMessage.class));

        Page<NotificationResponse> page = notificationService.getUserNotifications(
                userId, PageRequest.of(0, 20)
        );
        assertThat(page.getTotalElements()).isEqualTo(12);
    }

    @Test
    @DisplayName("Регистрация пользователя (user.created): отправка письма подтверждения и аудит в MongoDB")
    void processUserCreatedShouldSendConfirmationEmailWithVerificationUrl() {
        String eventId = UUID.randomUUID().toString();
        String userId = UUID.randomUUID().toString();

        UserCreatedEvent event = UserCreatedEvent.newBuilder()
                .setEventId(eventId)
                .setUserId(userId)
                .setEmail("newbie@example.com")
                .setRoles(List.of("ROLE_USER"))
                .setConfirmationToken("verify-token-999")
                .setCreatedAt(Instant.now())
                .build();

        notificationService.processUserCreated(event);

        ArgumentCaptor<SimpleMailMessage> mailCaptor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(mailCaptor.capture());
        SimpleMailMessage mail = mailCaptor.getValue();
        assertThat(mail.getTo()).containsExactly("newbie@example.com");
        assertThat(mail.getText()).contains("http://127.0.0.1:8082/api/v1/auth/confirm?token=verify-token-999");

        List<NotificationLog> logs = logRepository.findAll();
        assertThat(logs).hasSize(1);
        NotificationLog log = logs.getFirst();
        assertThat(log.getType()).isEqualTo(NotificationType.USER_REGISTRATION);
        assertThat(log.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(log.getRecipientEmail()).isEqualTo("newbie@example.com");
    }
}
