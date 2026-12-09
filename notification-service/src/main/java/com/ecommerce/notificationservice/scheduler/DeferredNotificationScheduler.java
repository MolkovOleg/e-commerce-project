package com.ecommerce.notificationservice.scheduler;

import com.ecommerce.notificationservice.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class DeferredNotificationScheduler {

    private final NotificationService notificationService;

    /**
     * Периодически проверяет отложенные (RATE_LIMITED) уведомления и доотправляет их,
     * когда корзина Leaky Bucket освободилась
     */
    @Scheduled(fixedDelayString = "${notification.retry.fixed-delay:2000}")
    public void retryDeferredNotifications() {
        int sentCount = notificationService.retryLimitedNotifications();
        if (sentCount > 0) {
            log.info("DeferredNotificationScheduler resent {} rate-limited notification(s)", sentCount);
        }
    }
}
