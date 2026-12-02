package com.ecommerce.notificationservice.scheduler;

import com.ecommerce.notificationservice.service.NotificationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DeferredNotificationSchedulerTest {

    @Mock
    private NotificationService notificationService;

    @InjectMocks
    private DeferredNotificationScheduler scheduler;

    @Test
    @DisplayName("Шедулер делегирует доотправку сервису уведомлений")
    void retryDeferredNotificationsShouldDelegateToService() {
        when(notificationService.retryLimitedNotifications()).thenReturn(2);

        scheduler.retryDeferredNotifications();

        verify(notificationService).retryLimitedNotifications();
    }
}
