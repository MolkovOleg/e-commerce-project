package com.ecommerce.common.security;

import com.ecommerce.common.exception.AccessDeniedException;

import java.util.Arrays;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

public final class RoleChecker {

    private RoleChecker() {
    }

    /**
     * Парсинг заголовка X-User-Roles ("ROLE_USER, ROLE_ADMIN")
     */
    public static Set<String> parseRoles(String rolesHeader) {
        if (rolesHeader == null || rolesHeader.isBlank()) {
            return Collections.emptySet();
        }

        return Arrays.stream(rolesHeader.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }

    /**
     * Проверка, что есть хотя бы одна из разрешенных ролей
     * Если такой нет, выбрасывает AccessDeniedException
     */
    public static void requireAnyRole(String rolesHeader, Role... allowedRoles) {
        Set<String> userRoles = parseRoles(rolesHeader);
        for (Role allowedRole : allowedRoles) {
            if (userRoles.contains(allowedRole.name())) {
                return;
            }
        }
        throw new AccessDeniedException("Access denied: required role is missing");
    }

    /**
     * Проверка, что запрос выполняет владелец профиля, либо администратор (IDOR)
     */
    public static void requireSelfOrAdmin(UUID currentUserId, String rolesHeader, UUID targetUserId) {
        if (currentUserId != null && Objects.equals(currentUserId, targetUserId)) {
            return;
        }

        Set<String> userRoles = parseRoles(rolesHeader);
        if (userRoles.contains(Role.ROLE_ADMIN.name())) {
            return;
        }

        throw new AccessDeniedException("Access denied: you can only access your own profile");
    }
}
