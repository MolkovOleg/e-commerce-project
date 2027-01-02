package com.ecommerce.notificationservice.service;

import com.ecommerce.common.event.OrderCreatedEvent;
import com.ecommerce.common.event.OrderStatusChangedEvent;
import com.ecommerce.common.event.UserCreatedEvent;
import com.ecommerce.notificationservice.domain.NotificationChannel;
import com.ecommerce.notificationservice.domain.NotificationLog;
import com.ecommerce.notificationservice.domain.NotificationStatus;
import com.ecommerce.notificationservice.domain.NotificationTemplate;
import com.ecommerce.notificationservice.domain.NotificationType;
import com.ecommerce.notificationservice.dto.NotificationResponse;
import com.ecommerce.notificationservice.ratelimit.LeakyBucketRateLimiter;
import com.ecommerce.notificationservice.repository.NotificationLogRepository;
import com.ecommerce.notificationservice.repository.NotificationTemplateRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import java.time.Instant;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NotificationServiceTest {

    @Mock
    private NotificationLogRepository logRepository;

    @Mock
    private NotificationTemplateRepository templateRepository;

    @Mock
    private LeakyBucketRateLimiter rateLimiter;

    @Mock
    private JavaMailSender mailSender;

    @Mock
    private MongoTemplate mongoTemplate;

    @InjectMocks
    private NotificationService notificationService;

    @Test
    @DisplayName("Создание заказа: отправка EMAIL и SMS с подстановкой шаблонов и записью SENT в MongoDB")
    void processedOrderCreatedShouldSendEmailAndSmsAndSaveLogsWhenAllowed() {
        OrderCreatedEvent event = OrderCreatedEvent.newBuilder()
                .setEventId("event-100")
                .setOrderId("order-100")
                .setUserId("user-100")
                .setUserEmail("buyer@example.com")
                .setTotalAmount("1500.00")
                .setItems(Collections.emptyList())
                .setStatus("RESERVED")
                .setCreatedAt(Instant.now())
                .build();

        NotificationTemplate emailTemplate = NotificationTemplate.builder()
                .type(NotificationType.ORDER_CREATED)
                .channel(NotificationChannel.EMAIL)
                .subjectTemplate("Order #{{orderId}}")
                .bodyTemplate("Total: {{totalAmount}}, status: {{status}}")
                .build();

        NotificationTemplate smsTemplate = NotificationTemplate.builder()
                .type(NotificationType.ORDER_CREATED)
                .channel(NotificationChannel.SMS)
                .subjectTemplate(null)
                .bodyTemplate("SMS order #{{orderId}}")
                .build();

        when(templateRepository.findAllByTypeAndActiveTrue(NotificationType.ORDER_CREATED))
                .thenReturn(List.of(emailTemplate, smsTemplate));
        when(logRepository.existsByEventIdAndChannel(anyString(), any(NotificationChannel.class)))
                .thenReturn(false);
        when(rateLimiter.tryAcquire(eq("user-100"), any(NotificationChannel.class))).thenReturn(true);

        notificationService.processOrderCreated(event);

        ArgumentCaptor<NotificationLog> logCaptor = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logRepository, times(2)).save(logCaptor.capture());

        List<NotificationLog> savedLogs = logCaptor.getAllValues();
        assertThat(savedLogs).hasSize(2);

        NotificationLog emailLog = savedLogs.getFirst();
        assertThat(emailLog.getRecipientEmail()).isEqualTo("buyer@example.com");
        assertThat(emailLog.getChannel()).isEqualTo(NotificationChannel.EMAIL);
        assertThat(emailLog.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(emailLog.getSubject()).isEqualTo("Order #order-100");
        assertThat(emailLog.getBody()).isEqualTo("Total: 1500.00, status: RESERVED");

        NotificationLog smsLog = savedLogs.get(1);
        assertThat(smsLog.getRecipientEmail()).isNull();
        assertThat(smsLog.getChannel()).isEqualTo(NotificationChannel.SMS);
        assertThat(smsLog.getSubject()).isNull();
        assertThat(smsLog.getBody()).isEqualTo("SMS order #order-100");

        ArgumentCaptor<SimpleMailMessage> mailCaptor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(mailCaptor.capture());
        assertThat(mailCaptor.getValue().getTo()).containsExactly("buyer@example.com");
        assertThat(mailCaptor.getValue().getSubject()).isEqualTo("Order #order-100");
    }

    @Test
    @DisplayName("Идемпотентность: пропуск дубликата события без вызова Rate Limiter и повтороной записи")
    void processOrderCreatedShouldSkipSendingWhenDuplicateEventDetected() {
        OrderCreatedEvent event = OrderCreatedEvent.newBuilder()
                .setEventId("event-dup")
                .setOrderId("order-200")
                .setUserId("user-300")
                .setTotalAmount("500.00")
                .setItems(Collections.emptyList())
                .setStatus("RESERVED")
                .setCreatedAt(Instant.now())
                .build();

        NotificationTemplate emailTemplate = NotificationTemplate.builder()
                .type(NotificationType.ORDER_CREATED)
                .channel(NotificationChannel.EMAIL)
                .subjectTemplate("Order #{{orderId}}")
                .bodyTemplate("Body")
                .build();

        when(templateRepository.findAllByTypeAndActiveTrue(NotificationType.ORDER_CREATED))
                .thenReturn(List.of(emailTemplate));
        when(logRepository.existsByEventIdAndChannel("event-dup", NotificationChannel.EMAIL))
                .thenReturn(true);

        notificationService.processOrderCreated(event);

        verify(rateLimiter, never()).tryAcquire(anyString(), any(NotificationChannel.class));
        verify(logRepository, never()).save(any(NotificationLog.class));
        verifyNoInteractions(mailSender);
    }

    @Test
    @DisplayName("Rate Limiter: сохранение статуса RATE_LIMITER при превышении лимита уведомлений")
    void processOrderCreatedShouldSaveRateLimitedLogWhenRateLimitExceeded() {
        OrderCreatedEvent event = OrderCreatedEvent.newBuilder()
                .setEventId("event-spam")
                .setOrderId("order-200")
                .setUserId("user-300")
                .setUserEmail("buyer@example.com")
                .setTotalAmount("500.00")
                .setItems(Collections.emptyList())
                .setStatus("RESERVED")
                .setCreatedAt(Instant.now())
                .build();

        NotificationTemplate emailTemplate = NotificationTemplate.builder()
                .type(NotificationType.ORDER_CREATED)
                .channel(NotificationChannel.EMAIL)
                .subjectTemplate("Order #{{orderId}}")
                .bodyTemplate("Body")
                .build();

        when(templateRepository.findAllByTypeAndActiveTrue(NotificationType.ORDER_CREATED))
                .thenReturn(List.of(emailTemplate));
        when(logRepository.existsByEventIdAndChannel(anyString(), any(NotificationChannel.class)))
                .thenReturn(false);
        when(rateLimiter.tryAcquire("user-300", NotificationChannel.EMAIL)).thenReturn(false);

        notificationService.processOrderCreated(event);

        ArgumentCaptor<NotificationLog> logCaptor = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logRepository).save(logCaptor.capture());

        NotificationLog savedLog = logCaptor.getValue();
        assertThat(savedLog.getRecipientEmail()).isEqualTo("buyer@example.com");
        assertThat(savedLog.getChannel()).isEqualTo(NotificationChannel.EMAIL);
        assertThat(savedLog.getStatus()).isEqualTo(NotificationStatus.RATE_LIMITED);
        assertThat(savedLog.getErrorMessage()).isEqualTo("Rate limit exceeded");
        assertThat(savedLog.getSubject()).isEqualTo("Order #order-200");
        assertThat(savedLog.getBody()).isEqualTo("Body");
        verifyNoInteractions(mailSender);
    }

    @Test
    @DisplayName("Смена статуса заказа: подстановка дефолтной причины когда равен null")
    void processOrderStatusChangedShouldRenderDefaultReasonWhenReasonIsNul() {
        OrderStatusChangedEvent event = OrderStatusChangedEvent.newBuilder()
                .setEventId("event-status-1")
                .setOrderId("order-500")
                .setUserId("user-300")
                .setUserEmail("buyer@example.com")
                .setOldStatus("RESERVED")
                .setNewStatus("CANCELLED")
                .setReason(null)
                .setUpdatedAt(Instant.now())
                .build();

        NotificationTemplate emailTemplate = NotificationTemplate.builder()
                .type(NotificationType.ORDER_STATUS_CHANGED)
                .channel(NotificationChannel.EMAIL)
                .subjectTemplate("Status: {{newStatus}}")
                .bodyTemplate("Changed {{oldStatus}} -> {{newStatus}}. Reason: {{reason}}")
                .build();

        when(templateRepository.findAllByTypeAndActiveTrue(NotificationType.ORDER_STATUS_CHANGED))
                .thenReturn(List.of(emailTemplate));
        when(logRepository.existsByEventIdAndChannel("event-status-1", NotificationChannel.EMAIL))
                .thenReturn(false);
        when(rateLimiter.tryAcquire("user-300", NotificationChannel.EMAIL)).thenReturn(true);

        notificationService.processOrderStatusChanged(event);

        ArgumentCaptor<NotificationLog> logCaptor = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logRepository).save(logCaptor.capture());

        NotificationLog savedLog = logCaptor.getValue();
        assertThat(savedLog.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(savedLog.getBody()).isEqualTo("Changed RESERVED -> CANCELLED. Reason: Not specified");
        verify(mailSender).send(any(SimpleMailMessage.class));
    }

    @Test
    @DisplayName("История уведомлений: возврат страницы уведомлений пользователя")
    void getUserNotificationsShouldReturnPagedResponses() {
        Pageable pageable = PageRequest.of(0, 10);
        NotificationLog logEntry = NotificationLog.builder()
                .id("log-1")
                .eventId("event-1")
                .userId("user-300")
                .orderId("order-200")
                .type(NotificationType.ORDER_CREATED)
                .channel(NotificationChannel.EMAIL)
                .status(NotificationStatus.SENT)
                .build();

        Page<NotificationLog> logPage = new PageImpl<>(List.of(logEntry), pageable, 1);
        when(logRepository.findAllByUserId("user-300", pageable)).thenReturn(logPage);

        Page<NotificationResponse> result = notificationService.getUserNotifications("user-300", pageable);

        assertThat(result.getTotalPages()).isEqualTo(1);
        assertThat(result.getContent().getFirst().id()).isEqualTo("log-1");
        assertThat(result.getContent().getFirst().status()).isEqualTo(NotificationStatus.SENT);
    }

    @Test
    @DisplayName("Регистрация пользователя: отправка письма со ссылкой подтверждения и запись SENT")
    void processUserCreatedShouldSendConfirmationEmailWithVerificationUrl() {
        UserCreatedEvent event = UserCreatedEvent.newBuilder()
                .setEventId("reg-event-1")
                .setUserId("user-reg-1")
                .setEmail("newuser@example.com")
                .setRoles(List.of("ROLE_USER"))
                .setConfirmationToken("token-abc-123")
                .setCreatedAt(Instant.now())
                .build();

        NotificationTemplate template = NotificationTemplate.builder()
                .type(NotificationType.USER_REGISTRATION)
                .channel(NotificationChannel.EMAIL)
                .subjectTemplate("Confirm your registration")
                .bodyTemplate("Verify: {{confirmationUrl}}")
                .build();

        when(templateRepository.findAllByTypeAndActiveTrue(NotificationType.USER_REGISTRATION))
                .thenReturn(List.of(template));
        when(logRepository.existsByEventIdAndChannel("reg-event-1", NotificationChannel.EMAIL))
                .thenReturn(false);
        when(rateLimiter.tryAcquire("user-reg-1", NotificationChannel.EMAIL)).thenReturn(true);

        notificationService.processUserCreated(event);

        ArgumentCaptor<SimpleMailMessage> mailCaptor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(mailCaptor.capture());
        SimpleMailMessage sentMail = mailCaptor.getValue();
        assertThat(sentMail.getTo()).containsExactly("newuser@example.com");
        assertThat(sentMail.getText()).contains("http://127.0.0.1:8082/api/v1/auth/confirm?token=token-abc-123");

        ArgumentCaptor<NotificationLog> logCaptor = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logRepository).save(logCaptor.capture());
        NotificationLog savedLog = logCaptor.getValue();
        assertThat(savedLog.getType()).isEqualTo(NotificationType.USER_REGISTRATION);
        assertThat(savedLog.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(savedLog.getRecipientEmail()).isEqualTo("newuser@example.com");
    }

    @Test
    @DisplayName("Регистрация без confirmationToken: пропуск отправки письма")
    void processUserCreatedShouldSkipWhenConfirmationTokenMissing() {
        UserCreatedEvent event = UserCreatedEvent.newBuilder()
                .setEventId("reg-event-2")
                .setUserId("user-reg-2")
                .setEmail("newuser@example.com")
                .setRoles(List.of("ROLE_USER"))
                .setConfirmationToken(null)
                .setCreatedAt(Instant.now())
                .build();

        notificationService.processUserCreated(event);

        verifyNoInteractions(templateRepository, rateLimiter, logRepository, mailSender);
    }

    @Test
    @DisplayName("Доотправка RATE_LIMITED: отправляет письмо, сбрасывает errorMessage и ставит SENT")
    void retryLimitedNotificationsShouldResendAndMarkSentWhenBucketAllows() {
        NotificationLog deferredLog = NotificationLog.builder()
                .id("log-deferred-1")
                .eventId("event-1")
                .userId("user-1")
                .recipientEmail("buyer@example.com")
                .type(NotificationType.ORDER_CREATED)
                .channel(NotificationChannel.EMAIL)
                .subject("Order #1")
                .body("Body text")
                .status(NotificationStatus.RATE_LIMITED)
                .errorMessage("Rate limit exceeded")
                .build();

        when(mongoTemplate.find(any(Query.class), eq(NotificationLog.class)))
                .thenReturn(List.of(deferredLog));
        when(mongoTemplate.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(NotificationLog.class))).thenReturn(deferredLog);
        when(rateLimiter.tryAcquire("user-1", NotificationChannel.EMAIL))
                .thenReturn(true);

        int sent = notificationService.retryLimitedNotifications();

        assertThat(sent).isEqualTo(1);
        verify(mailSender).send(any(SimpleMailMessage.class));
        assertThat(deferredLog.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(deferredLog.getErrorMessage()).isNull();
        verify(logRepository).save(deferredLog);
    }

    @Test
    @DisplayName("Доотправка: кэширует отклонённый канал в рамках одного тика без лишних запросов в Redis")
    void retryLimitedNotificationsShouldSkipRemainingLogsForThrottledChannelInSameTick() {
        NotificationLog log1 = NotificationLog.builder()
                .id("log-1")
                .eventId("event-1")
                .userId("user-1")
                .recipientEmail("buyer@example.com")
                .channel(NotificationChannel.EMAIL)
                .subject("Subj 1")
                .body("Body 1")
                .status(NotificationStatus.RATE_LIMITED)
                .build();

        NotificationLog log2 = NotificationLog.builder()
                .id("log-2")
                .eventId("event-2")
                .userId("user-1")
                .recipientEmail("buyer@example.com")
                .channel(NotificationChannel.EMAIL)
                .subject("Subj 2")
                .body("Body 2")
                .status(NotificationStatus.RATE_LIMITED)
                .build();

        when(mongoTemplate.find(any(Query.class), eq(NotificationLog.class)))
                .thenReturn(List.of(log1, log2));
        when(mongoTemplate.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(NotificationLog.class))).thenReturn(log1);
        when(rateLimiter.tryAcquire("user-1", NotificationChannel.EMAIL)).thenReturn(false);

        int sent = notificationService.retryLimitedNotifications();

        assertThat(sent).isZero();
        verify(rateLimiter, times(1)).tryAcquire("user-1", NotificationChannel.EMAIL);
        verifyNoInteractions(mailSender);
        assertThat(log1.getStatus()).isEqualTo(NotificationStatus.RATE_LIMITED);
        assertThat(log1.getNextRetryAt()).isNotNull();
        verify(logRepository).save(log1);
        verify(mongoTemplate, times(2)).updateMulti(any(Query.class), any(Update.class),
                eq(NotificationLog.class));
    }

    @Test
    @DisplayName("Доотправка при ошибке SMTP: инкрементирует retryCount и ставит FAILED на 5-й попытке")
    void retryLimitedNotificationsShouldIncrementRetryCountAndMarkFailedAfterMaxAttempts() {
        NotificationLog firstFailLog = NotificationLog.builder()
                .id("log-1")
                .eventId("event-1")
                .userId("user-1")
                .recipientEmail("buyer@example.com")
                .channel(NotificationChannel.EMAIL)
                .subject("Subj 1")
                .body("Body 1")
                .status(NotificationStatus.RATE_LIMITED)
                .retryCount(0)
                .build();

        NotificationLog fifthFailLog = NotificationLog.builder()
                .id("log-2")
                .eventId("event-2")
                .userId("user-2")
                .recipientEmail("buyer2@example.com")
                .channel(NotificationChannel.EMAIL)
                .subject("Subj 2")
                .body("Body 2")
                .status(NotificationStatus.RATE_LIMITED)
                .retryCount(4)
                .build();

        when(mongoTemplate.find(any(Query.class), eq(NotificationLog.class)))
                .thenReturn(List.of(firstFailLog, fifthFailLog));
        when(mongoTemplate.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(NotificationLog.class))).thenReturn(firstFailLog, fifthFailLog);
        when(rateLimiter.tryAcquire(anyString(), eq(NotificationChannel.EMAIL))).thenReturn(true);
        doThrow(new MailSendException("SMTP unavailable"))
                .when(mailSender).send(any(SimpleMailMessage.class));

        int sent = notificationService.retryLimitedNotifications();

        assertThat(sent).isZero();
        assertThat(firstFailLog.getRetryCount()).isEqualTo(1);
        assertThat(firstFailLog.getStatus()).isEqualTo(NotificationStatus.RATE_LIMITED);
        assertThat(firstFailLog.getProcessingStartedAt()).isNull();
        assertThat(firstFailLog.getNextRetryAt()).isNotNull();

        assertThat(fifthFailLog.getRetryCount()).isEqualTo(5);
        assertThat(fifthFailLog.getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(fifthFailLog.getProcessingStartedAt()).isNull();
        assertThat(fifthFailLog.getNextRetryAt()).isNull();
        verify(logRepository, times(2)).save(any(NotificationLog.class));
    }

    @Test
    @DisplayName("Пустой recipientEmail: сохраняет FAILED без обращения к Rate Limiter и SMTP")
    void processOrderCreatedShouldMarkEmailFailedWithoutRateLimiterWhenEmailIsEmpty() {
        OrderCreatedEvent event = OrderCreatedEvent.newBuilder()
                .setEventId("event-no-email")
                .setOrderId("order-300")
                .setUserId("user-300")
                .setUserEmail("  ")
                .setTotalAmount("900.00")
                .setItems(Collections.emptyList())
                .setStatus("RESERVED")
                .setCreatedAt(Instant.now())
                .build();

        NotificationTemplate emailTemplate = NotificationTemplate.builder()
                .type(NotificationType.ORDER_CREATED)
                .channel(NotificationChannel.EMAIL)
                .subjectTemplate("Order #{{orderId}}")
                .bodyTemplate("Total: {{totalAmount}}")
                .build();

        when(templateRepository.findAllByTypeAndActiveTrue(NotificationType.ORDER_CREATED))
                .thenReturn(List.of(emailTemplate));
        when(logRepository.existsByEventIdAndChannel(event.getEventId(), emailTemplate.getChannel()))
                .thenReturn(Boolean.FALSE);

        notificationService.processOrderCreated(event);

        ArgumentCaptor<NotificationLog> logCaptor = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logRepository).save(logCaptor.capture());

        NotificationLog savedLog = logCaptor.getValue();
        assertThat(savedLog.getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(savedLog.getErrorMessage()).isEqualTo("Recipient email is empty");
        verifyNoInteractions(rateLimiter, mailSender);
    }

    @Test
    @DisplayName("Доотправка: пропускает запись, если её уже захватила другая реплика")
    void retryLimitedNotificationsShouldSkipWhenAlreadyClaimedByAnotherInstance() {
        NotificationLog defferedLog = NotificationLog.builder()
                .id("log-claimed-elsewhere")
                .eventId("event-9")
                .userId("user-9")
                .recipientEmail("buyer@example.com")
                .channel(NotificationChannel.EMAIL)
                .subject("Subj")
                .body("Body")
                .status(NotificationStatus.RATE_LIMITED)
                .build();

        when(mongoTemplate.find(any(Query.class), eq(NotificationLog.class)))
                .thenReturn(List.of(defferedLog));
        when(mongoTemplate.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(NotificationLog.class))).thenReturn(null);
        int sent = notificationService.retryLimitedNotifications();

        assertThat(sent).isZero();
        verifyNoInteractions(rateLimiter, mailSender);
        verify(logRepository, never()).save(any());
    }

    @Test
    @DisplayName("renderTemplate: однопроходная подстановка не раскрывает плейсхолдеры и символы $ из значений")
    void processOrderStatusChangedShouldNotReinterpolatePlaceholderInsideVariableValue() {
        OrderStatusChangedEvent event = OrderStatusChangedEvent.newBuilder()
                .setEventId("event-tpl-1")
                .setOrderId("order-77")
                .setUserId("user-77")
                .setUserEmail("buyer@example.com")
                .setOldStatus("RESERVED")
                .setNewStatus("CANCELLED")
                .setReason("See {{orderId}} and refund $50")
                .setUpdatedAt(Instant.now())
                .build();

        NotificationTemplate emailTemplate = NotificationTemplate.builder()
                .type(NotificationType.ORDER_STATUS_CHANGED)
                .channel(NotificationChannel.EMAIL)
                .subjectTemplate("Status: {{newStatus}}")
                .bodyTemplate("Order #{{orderId}}. Reason: {{reason}}")
                .build();

        when(templateRepository.findAllByTypeAndActiveTrue(NotificationType.ORDER_STATUS_CHANGED))
                .thenReturn(List.of(emailTemplate));
        when(logRepository.existsByEventIdAndChannel("event-tpl-1", NotificationChannel.EMAIL))
                .thenReturn(Boolean.FALSE);
        when(rateLimiter.tryAcquire("user-77", NotificationChannel.EMAIL))
                .thenReturn(Boolean.TRUE);

        notificationService.processOrderStatusChanged(event);

        ArgumentCaptor<NotificationLog> logCaptor = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logRepository).save(logCaptor.capture());

        NotificationLog savedLog = logCaptor.getValue();
        assertThat(logCaptor.getValue().getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(logCaptor.getValue().getBody())
                .isEqualTo("Order #order-77. Reason: See {{orderId}} and refund $50");
        verify(mailSender).send(any(SimpleMailMessage.class));
    }
}


