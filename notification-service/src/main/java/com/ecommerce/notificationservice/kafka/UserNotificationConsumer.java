package com.ecommerce.notificationservice.kafka;

import com.ecommerce.common.event.UserCreatedEvent;
import com.ecommerce.notificationservice.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class UserNotificationConsumer {

    private static final String USER_CREATED_EVENT = "user.created";

    private final NotificationService notificationService;

    @KafkaListener(
            topics = USER_CREATED_EVENT,
            groupId = "${spring.kafka.consumer.group-id}"
    )
    public void consumeUserCreatedEvent(UserCreatedEvent event) {
        log.info("Kafka Consumer: received UserCreatedEvent eventId={}, userId={}, email={}",
                event.getEventId(), event.getUserId(), event.getEmail());
        notificationService.processUserCreated(event);
    }
}
