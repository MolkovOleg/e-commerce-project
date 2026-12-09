package com.ecommerce.authservice.kafka;

import com.ecommerce.authservice.domain.User;
import com.ecommerce.authservice.domain.UserStatus;
import com.ecommerce.authservice.repository.UserRepository;
import com.ecommerce.common.event.UserRolesUpdatedEvent;
import com.ecommerce.common.security.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserRolesUpdatedConsumerTest {

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private UserRolesUpdatedConsumer consumer;

    @Test
    @DisplayName("Обновление ролей: неизвестные роли отфильтровываются, валидные сохраняются")
    void shouldUpdateValidRolesAndIgnoreUnknownOnes() {
        UUID userId = UUID.randomUUID();
        User user = User.builder()
                .id(userId)
                .email("user@example.com")
                .passwordHash("hash")
                .status(UserStatus.ACTIVE)
                .roles(Set.of(Role.ROLE_USER))
                .build();

        UserRolesUpdatedEvent event = UserRolesUpdatedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setUserId(userId.toString())
                .setRoles(List.of("ROLE_MANAGER", "ROLE_GOD"))
                .setUpdatedAt(Instant.now())
                .build();

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        consumer.handleUserRolesUpdated(event);

        assertThat(user.getRoles()).containsExactlyInAnyOrder(Role.ROLE_MANAGER);
        verify(userRepository).save(user);
    }

    @Test
    @DisplayName("Если пользователь не найден в auth_db, событие пропускается без сохранения")
    void shouldSkipWhenUserNotFound() {
        UUID userId = UUID.randomUUID();
        UserRolesUpdatedEvent event = UserRolesUpdatedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setUserId(userId.toString())
                .setRoles(List.of("ROLE_MANAGER"))
                .setUpdatedAt(Instant.now())
                .build();

        when(userRepository.findById(userId)).thenReturn(Optional.empty());

        consumer.handleUserRolesUpdated(event);
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    @DisplayName("Некорректный UUID в событии логируется и пробрасывает исключение")
    void shouldRethrowOnInvalidUserId() {
        UserRolesUpdatedEvent event = UserRolesUpdatedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setUserId("not-a-uuid")
                .setRoles(List.of("ROLE_USER"))
                .setUpdatedAt(Instant.now())
                .build();

        assertThatThrownBy(() -> consumer.handleUserRolesUpdated(event))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not-a-uuid");
    }
}
