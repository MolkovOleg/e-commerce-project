package com.ecommerce.authservice.dto;

import com.ecommerce.authservice.domain.UserStatus;
import lombok.Builder;

import java.util.UUID;

/**
 * Ответ на регистрацию нового пользователя без токенов
 */
@Builder
public record RegisterResponse(
        UUID userId,
        String email,
        UserStatus status,
        String message
) {
}
