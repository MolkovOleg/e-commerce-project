package com.ecommerce.authservice.security;

import com.ecommerce.authservice.config.JwtConfig;
import com.ecommerce.authservice.domain.User;
import com.ecommerce.authservice.domain.UserStatus;
import com.ecommerce.common.security.Role;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Date;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JwtServiceTest {

    private static final String SECRET = "kgy0iUhUm9BkRXwFrw8ksMpP5TmT3tE/o92K2Kjj6ys=";

    private JwtService jwtService;
    private JwtConfig jwtConfig;

    @BeforeEach
    void setUp() {
        jwtConfig = new JwtConfig();
        jwtConfig.setSecretKey(SECRET);
        jwtConfig.setAccessTokenExpirationMs(900_000L);
        jwtConfig.setRefreshTokenExpirationMs(604_800_000L);
        jwtService = new JwtService(jwtConfig);
    }

    @Test
    @DisplayName("Генерация Access Token: корректная валидация и извлечение email, userId и ролей")
    void shouldGenerateValidTokenAndExtractAllClaims() {
        UUID userId = UUID.randomUUID();
        User user = User.builder()
                .id(userId)
                .email("gelo@example.com")
                .status(UserStatus.ACTIVE)
                .roles(Set.of(Role.ROLE_USER, Role.ROLE_MANAGER))
                .build();

        String token = jwtService.generateAccessToken(user);

        assertThat(jwtService.isTokenValid(token)).isTrue();
        assertThat(jwtService.extractEmail(token)).isEqualTo("gelo@example.com");
        assertThat(jwtService.extractUserId(token)).isEqualTo(userId);
        assertThat(jwtService.extractRoles(token)).containsExactlyInAnyOrder(
                "ROLE_USER", "ROLE_MANAGER"
        );
    }

    @Test
    @DisplayName("Просроченный токен не проходит валидацию")
    void shouldReturnFalseForExpiredToken() {
        jwtConfig.setAccessTokenExpirationMs(-60_000L);
        User user = User.builder()
                .id(UUID.randomUUID())
                .email("expired@example.com")
                .status(UserStatus.ACTIVE)
                .roles(Set.of(Role.ROLE_USER))
                .build();

        String token = jwtService.generateAccessToken(user);
        assertThat(jwtService.isTokenValid(token)).isFalse();
    }

    @Test
    @DisplayName("Токен с неверной подписью или невалидным форматом возвращает false")
    void shouldReturnFalseForInvalidSignatureOrMalformedToken() {
        String otherSecret = Base64.getEncoder()
                .encodeToString("another-very-long-secret-key-for-hmac-256".getBytes());

        String foreignToken = Jwts.builder()
                .subject("hacker@example.com")
                .expiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(Base64.getDecoder().decode(otherSecret)))
                .compact();

        assertThat(jwtService.isTokenValid(foreignToken)).isFalse();
        assertThat(jwtService.isTokenValid("not.a.jwt")).isFalse();
        assertThat(jwtService.isTokenValid("")).isFalse();
    }

    @Test
    @DisplayName("Токен без expiration отклоняется без NPE")
    void shouldReturnFalseWhenExpirationMissing() {
        String tokenWithoutExp = Jwts.builder()
                .subject("noexp@example.com")
                .signWith(Keys.hmacShaKeyFor(Base64.getDecoder().decode(SECRET)))
                .compact();

        assertThat(jwtService.isTokenValid(tokenWithoutExp)).isFalse();
        assertThat(jwtService.parseClaimsIfValid(tokenWithoutExp)).isNull();
    }

}