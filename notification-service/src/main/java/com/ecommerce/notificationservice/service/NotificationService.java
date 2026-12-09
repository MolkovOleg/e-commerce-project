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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationService {

    private static final int MAX_RETRY_ATTEMPTS = 5;
    private final NotificationLogRepository logRepository;
    private final NotificationTemplateRepository templateRepository;
    private final LeakyBucketRateLimiter rateLimiter;
    private final JavaMailSender mailSender;
    @Value("${app.base-url:http://127.0.0.1:8082}")
    private String baseUrl = "http://127.0.0.1:8082";

    @Value("${app.mail.from:noreply@ecommerce.local}")
    private String mailFrom = "noreply@ecommerce.local";

    /**
     * Обработка регистрации пользователя (user.created): отправляем письмо со ссылкой подтверждением
     */
    public void processUserCreated(UserCreatedEvent event) {
        log.info("Processing UserCreatedEvent: eventId={}, userId={}",
                event.getEventId(), event.getUserId());

        if (!StringUtils.hasText(event.getConfirmationToken())) {
            log.warn("UserCreatedEvent has no confirmationToken, skipping email: eventId={}, userId={}",
                    event.getEventId(), event.getUserId());
            return;
        }

        String confirmationUrl = UriComponentsBuilder.fromHttpUrl(baseUrl)
                .path("/api/v1/auth/confirm")
                .queryParam("token", event.getConfirmationToken())
                .toUriString();

        Map<String, String> variables = new HashMap<>();
        variables.put("userId", event.getUserId());
        variables.put("email", event.getEmail());
        variables.put("confirmationUrl", confirmationUrl);

        processNotification(
                event.getEventId(),
                event.getUserId(),
                null,
                event.getEmail(),
                NotificationType.USER_REGISTRATION,
                variables
        );
    }

    /**
     * Обработка события создания заказа (order.created)
     */
    public void processOrderCreated(OrderCreatedEvent event) {
        log.info("Processing OrderCreatedEvent: eventId={}, orderId={}, userId={}",
                event.getEventId(), event.getOrderId(), event.getUserId());

        Map<String, String> variables = new HashMap<>();
        variables.put("orderId", event.getOrderId());
        variables.put("userId", event.getUserId());
        variables.put("totalAmount", event.getTotalAmount());
        variables.put("status", event.getStatus());

        processNotification(
                event.getEventId(),
                event.getUserId(),
                event.getOrderId(),
                event.getUserEmail(),
                NotificationType.ORDER_CREATED,
                variables
        );
    }

    /**
     * Обработка события изменения статуса заказа (order.status-changed)
     */
    public void processOrderStatusChanged(OrderStatusChangedEvent event) {
        log.info("Processing OrderStatusChangedEvent: eventId={}, orderId={}, status={} -> {}",
                event.getEventId(), event.getOrderId(), event.getOldStatus(), event.getNewStatus());

        Map<String, String> variables = new HashMap<>();
        variables.put("orderId", event.getOrderId());
        variables.put("userId", event.getUserId());
        variables.put("oldStatus", event.getOldStatus());
        variables.put("newStatus", event.getNewStatus());
        variables.put("reason", event.getReason() != null ? event.getReason() : "Not specified");

        processNotification(
                event.getEventId(),
                event.getUserId(),
                event.getOrderId(),
                event.getUserEmail(),
                NotificationType.ORDER_STATUS_CHANGED,
                variables
        );
    }

    /**
     * Получение истории уведомлений пользователя с пагинацией
     */
    public Page<NotificationResponse> getUserNotifications(String userId, Pageable pageable) {
        return logRepository.findAllByUserId(userId, pageable)
                .map(this::mapToNotificationResponse);
    }

    /**
     * Доотправляет отложенные (RATE_LIMITED) уведомления, когда корзина Leaky Bucket освободилась.
     *
     * @return количество успешно доотправленных уведомлений
     */

    public int retryLimitedNotifications() {
        List<NotificationLog> deferredLogs = logRepository
                .findTop50ByStatusOrderByCreatedAtAsc(NotificationStatus.RATE_LIMITED);
        if (deferredLogs.isEmpty()) {
            return 0;
        }

        int sentCount = 0;

        // Кэшируем уже переполненные связки userId:channel в рамках текущего тика, чтобы не заходить в Redis
        Set<String> throttledKeys = new HashSet<>();

        for (NotificationLog deferredLog : deferredLogs) {
            NotificationChannel channel = deferredLog.getChannel();
            String rateLimitKey = deferredLog.getUserId() + ":" + channel.name();
            if (throttledKeys.contains(rateLimitKey)) {
                continue;
            }

            if (!rateLimiter.tryAcquire(deferredLog.getUserId(), channel)) {
                throttledKeys.add(rateLimitKey);
                continue;
            }

            try {
                sendNotification(
                        deferredLog.getUserId(),
                        deferredLog.getRecipientEmail(),
                        channel,
                        deferredLog.getSubject(),
                        deferredLog.getBody()
                );
                deferredLog.setStatus(NotificationStatus.SENT);
                deferredLog.setErrorMessage(null);
                logRepository.save(deferredLog);
                sentCount++;
                log.info("Deferred notification resent: id={}, eventId={}, channel={}",
                        deferredLog.getId(), deferredLog.getEventId(), channel);
            } catch (Exception ex) {
                int nextRetryCount = deferredLog.getRetryCount() + 1;
                deferredLog.setRetryCount(nextRetryCount);
                deferredLog.setErrorMessage("Retry delivery failed: " + ex.getMessage());

                if (nextRetryCount >= MAX_RETRY_ATTEMPTS) {
                    deferredLog.setStatus(NotificationStatus.FAILED);
                    log.error("Deferred notification marked as FAILED after {} attempts: id={}, eventId={}, channel={}",
                            nextRetryCount, deferredLog.getId(), deferredLog.getEventId(), channel, ex);
                } else {
                    log.error("Failed to resend deferred notification (attempt {}/{}): id={}, " +
                                    "eventId={}, channel={}, error={}",
                            nextRetryCount, MAX_RETRY_ATTEMPTS, deferredLog.getId(),
                            deferredLog.getEventId(), channel, ex.getMessage(), ex);
                }
                logRepository.save(deferredLog);
            }
        }
        return sentCount;
    }

    private void processNotification(
            String eventId,
            String userId,
            String orderId,
            String recipientEmail,
            NotificationType type,
            Map<String, String> variables) {

        List<NotificationTemplate> templates = templateRepository.findAllByTypeAndActiveTrue(type);

        if (templates.isEmpty()) {
            log.warn("No active templates found for NotificationType={}", type);
            return;
        }

        String normalizedEmail = recipientEmail != null ? recipientEmail.trim() : "";

        for (NotificationTemplate template : templates) {
            NotificationChannel channel = template.getChannel();

            // 1. Проверка идемпотентности
            if (logRepository.existsByEventIdAndChannel(eventId, channel)) {
                log.info("Duplicate even detected, skipping: eventId={}, channel={}", eventId, channel);
                continue;
            }
            // 2. Рендеринг шаблона ДО проверки Rate Limiter, чтобы планировщик смог позже доотправить готовый текст
            String subject = renderTemplate(template.getSubjectTemplate(), variables);
            String body = renderTemplate(template.getBodyTemplate(), variables);
            String targetEmail = channel == NotificationChannel.EMAIL ? normalizedEmail : null;


            // 3. Проверка Rate Limiter (защита от спама)
            boolean allowed = rateLimiter.tryAcquire(userId, channel);
            if (!allowed) {
                log.warn("Notification dropped due to rate limit: userId={}, type={}, channel={}",
                        userId, type, channel);

                NotificationLog rateLimitedLog = NotificationLog.builder()
                        .eventId(eventId)
                        .userId(userId)
                        .orderId(orderId)
                        .recipientEmail(targetEmail)
                        .type(type)
                        .channel(channel)
                        .subject(subject)
                        .body(body)
                        .status(NotificationStatus.RATE_LIMITED)
                        .errorMessage("Rate limit exceeded")
                        .createdAt(Instant.now())
                        .build();

                logRepository.save(rateLimitedLog);
                continue;
            }

            // 4. Имитация отправки (Реальный SMTP для Email и лог-заглушка для SMS)
            sendNotification(userId, targetEmail, channel, subject, body);

            // 5. Сохранение аудита в MongoDB
            NotificationLog sentLog = NotificationLog.builder()
                    .eventId(eventId)
                    .userId(userId)
                    .orderId(orderId)
                    .recipientEmail(targetEmail)
                    .type(type)
                    .channel(channel)
                    .subject(subject)
                    .body(body)
                    .status(NotificationStatus.SENT)
                    .createdAt(Instant.now())
                    .build();

            logRepository.save(sentLog);
            log.info("Notification successfully sent and audited: eventId={}, userId={}, channel={}",
                    eventId, userId, channel);
        }
    }

    private void sendNotification(
            String userId,
            String recipientEmail,
            NotificationChannel channel,
            String subject,
            String body) {
        switch (channel) {
            case EMAIL -> sendEmail(userId, recipientEmail, subject, body);
            case SMS -> log.info("[SMS] To userId={}, Message: '{}'", userId, body);
            default -> log.warn("Unsupported channel: {}", channel);
        }
    }

    private void sendEmail(String userId, String recipientEmail, String subject, String body) {
        if (!StringUtils.hasText(recipientEmail)) {
            log.warn("Recipient email is empty, skipping SMTP delivery: userId={}, subject='{}'",
                    userId, subject);
            return;
        }

        SimpleMailMessage mail = new SimpleMailMessage();
        mail.setFrom(mailFrom);
        mail.setTo(recipientEmail);
        mail.setSubject(subject != null ? subject : "");
        mail.setText(body != null ? body : "");

        mailSender.send(mail);
        log.info("[EMAIL] To={}, Subject='{}'", recipientEmail, subject);
    }

    private String renderTemplate(String template, Map<String, String> variables) {
        if (template == null) {
            return null;
        }
        String rendered = template;
        for (Map.Entry<String, String> entry : variables.entrySet()) {
            String value = entry.getValue() != null ? entry.getValue() : "";
            rendered = rendered.replace("{{" + entry.getKey() + "}}", value);
        }
        return rendered;
    }

    private NotificationResponse mapToNotificationResponse(NotificationLog notification) {
        return NotificationResponse.builder()
                .id(notification.getId())
                .eventId(notification.getEventId())
                .userId(notification.getUserId())
                .orderId(notification.getOrderId())
                .recipientEmail(notification.getRecipientEmail())
                .type(notification.getType())
                .channel(notification.getChannel())
                .subject(notification.getSubject())
                .body(notification.getBody())
                .status(notification.getStatus())
                .errorMessage(notification.getErrorMessage())
                .createdAt(notification.getCreatedAt())
                .build();
    }
}
