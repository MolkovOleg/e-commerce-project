package com.ecommerce.userservice.kafka;

import com.ecommerce.common.event.UserCreatedEvent;
import com.ecommerce.common.security.Role;
import com.ecommerce.userservice.domain.ProcessedEvent;
import com.ecommerce.userservice.domain.UserProfile;
import com.ecommerce.userservice.domain.UserProfileStatus;
import com.ecommerce.userservice.repository.ProcessedEventRepository;
import com.ecommerce.userservice.repository.UserProfileRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserCreatedEventConsumerTest {

    @Mock
    private ProcessedEventRepository processedEventRepository;

    @Mock
    private UserProfileRepository userProfileRepository;

    @InjectMocks
    private UserCreatedEventConsumer consumer;

    @Test
    @DisplayName("Новое событие UserCreatedEvent создаёт профиль, отфильтровывает неизвестные роли и сохраняет eventId")
    void shouldCreateProfileAndSaveProcessedEvent() {
        String eventId = UUID.randomUUID().toString();
        String userId = UUID.randomUUID().toString();
        UserCreatedEvent event = UserCreatedEvent.newBuilder()
                .setEventId(eventId)
                .setUserId(userId)
                .setEmail("bob@example.com")
                .setRoles(List.of("ROLE_USER", "ROLE_GOD"))
                .setConfirmationToken("confirmation-token")
                .setCreatedAt(Instant.now())
                .build();

        when(processedEventRepository.existsById(eventId)).thenReturn(false);

        consumer.handleUserCreatedEvent(event);

        ArgumentCaptor<UserProfile> profileCaptor = ArgumentCaptor.forClass(UserProfile.class);
        verify(userProfileRepository).save(profileCaptor.capture());
        UserProfile saved = profileCaptor.getValue();
        assertThat(saved.getId().toString()).isEqualTo(userId);
        assertThat(saved.getEmail()).isEqualTo("bob@example.com");
        assertThat(saved.getStatus()).isEqualTo(UserProfileStatus.ACTIVE);
        assertThat(saved.getRoles()).containsExactly(Role.ROLE_USER);

        ArgumentCaptor<ProcessedEvent> eventCaptor = ArgumentCaptor.forClass(ProcessedEvent.class);
        verify(processedEventRepository).save(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getEventId()).isEqualTo(eventId);
    }

    @Test
    @DisplayName("Повторное событие с тем же eventId пропускается (идемпотентность)")
    void shouldSkipAlreadyProcessedEvent() {
        String eventId = UUID.randomUUID().toString();
        UserCreatedEvent event = UserCreatedEvent.newBuilder()
                .setEventId(eventId)
                .setUserId(UUID.randomUUID().toString())
                .setEmail("dup@example.com")
                .setRoles(List.of("ROLE_USER"))
                .setConfirmationToken("confirmation-token")
                .setCreatedAt(Instant.now())
                .build();

        when(processedEventRepository.existsById(eventId)).thenReturn(true);

        consumer.handleUserCreatedEvent(event);

        verify(userProfileRepository, never()).save(any(UserProfile.class));
        verify(processedEventRepository, never()).save(any(ProcessedEvent.class));
    }

    @Test
    @DisplayName("Если список ролей в событии null, по умолчанию назначается ROLE_USER")
    void shouldFallbackToRoleUserWhenRolesNull() {
        String eventId = UUID.randomUUID().toString();
        UUID userId = UUID.randomUUID();
        UserCreatedEvent event = mock(UserCreatedEvent.class);
        when(event.getEventId()).thenReturn(eventId);
        when(event.getUserId()).thenReturn(userId.toString());
        when(event.getEmail()).thenReturn("nullroles@example.com");
        when(event.getRoles()).thenReturn(null);
        when(processedEventRepository.existsById(eventId)).thenReturn(false);

        consumer.handleUserCreatedEvent(event);

        ArgumentCaptor<UserProfile> profileCaptor = ArgumentCaptor.forClass(UserProfile.class);
        verify(userProfileRepository).save(profileCaptor.capture());
        assertThat(profileCaptor.getValue().getRoles()).containsExactly(Role.ROLE_USER);
    }
}
