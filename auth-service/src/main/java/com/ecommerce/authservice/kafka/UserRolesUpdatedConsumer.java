package com.ecommerce.authservice.kafka;

import com.ecommerce.authservice.domain.User;
import com.ecommerce.authservice.repository.UserRepository;
import com.ecommerce.common.event.UserRolesUpdatedEvent;
import com.ecommerce.common.security.Role;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class UserRolesUpdatedConsumer {

    private final UserRepository userRepository;

    @Transactional
    @KafkaListener(topics = "user.roles-updated", groupId = "auth-service-group")
    public void handleUserRolesUpdated(UserRolesUpdatedEvent event) {
        log.info("Received UserRolesUpdatedEvent for userId={}", event.getUserId());

        try {
            UUID userId = UUID.fromString(event.getUserId());
            User user = userRepository.findById(userId).orElse(null);
            if (user == null) {
                log.warn("User with id={} not found in auth-service, skipping role update",
                        event.getUserId());
                return;
            }

            Set<Role> newRoles = event.getRoles().stream()
                    .map(roleName -> {
                        try {
                            return Role.valueOf(roleName);
                        } catch (IllegalArgumentException ex) {
                            log.warn("Unknown role: {}", roleName);
                            return null;
                        }
                    })
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            user.setRoles(newRoles);
            userRepository.save(user);
            log.info("Successfully updated roles for userId={} to {}", userId, newRoles);
        } catch (Exception ex) {
            log.error("Failed to process UserRolesUpdatedEvent: {}", ex.getMessage(), ex);
            throw ex;
        }
    }
}
