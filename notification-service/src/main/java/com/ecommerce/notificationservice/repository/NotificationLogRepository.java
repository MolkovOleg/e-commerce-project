package com.ecommerce.notificationservice.repository;

import com.ecommerce.notificationservice.domain.NotificationChannel;
import com.ecommerce.notificationservice.domain.NotificationLog;
import com.ecommerce.notificationservice.domain.NotificationStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

public interface NotificationLogRepository extends MongoRepository<NotificationLog, String> {

    boolean existsByEventIdAndChannel(String eventId, NotificationChannel channel);

    Page<NotificationLog> findAllByUserId(String userId, Pageable pageable);

    List<NotificationLog> findTop50ByStatusOrderByCreatedAtAsc(NotificationStatus status);
}
