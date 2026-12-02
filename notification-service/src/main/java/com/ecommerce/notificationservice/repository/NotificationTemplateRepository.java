package com.ecommerce.notificationservice.repository;

import com.ecommerce.notificationservice.domain.NotificationChannel;
import com.ecommerce.notificationservice.domain.NotificationTemplate;
import com.ecommerce.notificationservice.domain.NotificationType;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

public interface NotificationTemplateRepository extends MongoRepository<NotificationTemplate, String> {

    List<NotificationTemplate> findAllByTypeAndActiveTrue(NotificationType type);

    boolean existsByTypeAndChannel(NotificationType type, NotificationChannel channel);
}
