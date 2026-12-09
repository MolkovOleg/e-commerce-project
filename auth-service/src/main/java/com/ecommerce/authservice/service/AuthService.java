package com.ecommerce.authservice.service;

import com.ecommerce.authservice.config.JwtConfig;
import com.ecommerce.authservice.domain.RefreshToken;
import com.ecommerce.authservice.domain.User;
import com.ecommerce.authservice.domain.UserStatus;
import com.ecommerce.authservice.dto.AuthResponse;
import com.ecommerce.authservice.dto.LoginRequest;
import com.ecommerce.authservice.dto.RefreshTokenRequest;
import com.ecommerce.authservice.dto.RegisterRequest;
import com.ecommerce.authservice.dto.RegisterResponse;
import com.ecommerce.authservice.repository.RefreshTokenRepository;
import com.ecommerce.authservice.repository.UserRepository;
import com.ecommerce.authservice.security.JwtService;
import com.ecommerce.common.event.UserCreatedEvent;
import com.ecommerce.common.exception.ConflictException;
import com.ecommerce.common.security.Role;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private static final String USER_CREATED_TOPIC = "user.created";
    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final JwtConfig jwtConfig;
    private final AuthenticationManager authenticationManager;
    private final KafkaTemplate<String, UserCreatedEvent> kafkaTemplate;

    /**
     * ************************************
     * Основные public методы Auth Service
     * ************************************
     */
    @Transactional
    public RegisterResponse register(RegisterRequest request) {
        if (userRepository.existsByEmail(request.email())) {
            throw new ConflictException("User with email " + request.email() + " already exists");
        }

        String confirmationToken = UUID.randomUUID().toString();

        // Сохранение учетных данных пользователя в базу данных до подтверждения email
        User user = User.builder()
                .email(request.email())
                .passwordHash(passwordEncoder.encode(request.password()))
                .status(UserStatus.PENDING)
                .roles(Set.of(Role.ROLE_USER))
                .confirmationToken(confirmationToken)
                .build();

        User savedUser;
        try {
            // Форсируем отправку INSERT в базу данных,
            // чтобы поймать DataIntegrityViolationException при параллельных запросах
            savedUser = userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException ex) {
            log.warn("Concurrent registration conflict for email {}: {}", request.email(), ex.getMessage());
            throw new ConflictException("User with email " + request.email() + " already exists");
        }

        // Отправка Avro-события через Kafka для сервиса user-service (и далее notification-service)
        sendUserCreatedEvent(savedUser);

        // Возврат простого ответа о регистрации пользователя без токенов
        return RegisterResponse.builder()
                .userId(savedUser.getId())
                .email(savedUser.getEmail())
                .status(savedUser.getStatus())
                .message("Registration successful. Please confirm your email before logging in")
                .build();
    }

    @Transactional
    public AuthResponse login(LoginRequest request) {
        // Проверяем логин и пароль через Spring Security AuthenticationManager
        authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(request.email(), request.password())
        );

        User user = userRepository.findByEmail(request.email())
                .orElseThrow(() -> new IllegalArgumentException("Invalid email or password"));

        if (user.getStatus() == UserStatus.BLOCKED) {
            throw new LockedException("User account is blocked");
        }

        if (user.getStatus() == UserStatus.PENDING) {
            throw new DisabledException("User account is not activated. Please confirm your email");
        }

        return generateAuthResponse(user);
    }

    @Transactional
    public AuthResponse refreshToken(RefreshTokenRequest request) {
        RefreshToken token = refreshTokenRepository.findByTokenHash(request.refreshToken())
                .orElseThrow(() -> new IllegalArgumentException("Invalid refresh token"));

        if (token.isRevoked() || token.isExpired()) {
            throw new IllegalArgumentException("Refresh token is revoked or expired");
        }

        User user = token.getUser();
        if (user.getStatus() == UserStatus.BLOCKED) {
            throw new LockedException("User account is blocked");
        }

        if (user.getStatus() == UserStatus.PENDING) {
            throw new DisabledException("User account is not activated. Please confirm your email");
        }

        token.setRevoked(true);

        return generateAuthResponse(token.getUser());
    }

    /**
     * Подтверждение регистрации пользователя по-одноразовому токену из письма.
     * Перевод аккаунта из PENDING в ACTIVE и сброс токена
     */
    @Transactional
    public void confirmRegistration(String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("Confirmation token cannot be empty");
        }

        User user = userRepository.findByConfirmationToken(token)
                .orElseThrow(() -> new IllegalArgumentException("Invalid confirmation token"));

        if (user.getStatus() == UserStatus.BLOCKED) {
            throw new LockedException("User account is blocked");
        }

        user.setStatus(UserStatus.ACTIVE);
        user.setConfirmationToken(null);
        userRepository.save(user);
        log.info("User {} successfully confirmed email registration", user.getEmail());
    }

    /**
     * ********************************************
     * Вспомогательные private методы Auth Service
     * ********************************************
     */
    private void sendUserCreatedEvent(User user) {
        // Создание события по Avro шаблону
        UserCreatedEvent event = UserCreatedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setUserId(user.getId().toString())
                .setEmail(user.getEmail())
                .setRoles(user.getRoles().stream().map(Enum::name).toList())
                .setConfirmationToken(user.getConfirmationToken())
                .setCreatedAt(Instant.now())
                .build();

        // Отправка события по Kafka с логированием статуса
        kafkaTemplate.send(USER_CREATED_TOPIC, user.getId().toString(), event)
                .whenComplete((result, ex) -> {
                    if (ex != null) {
                        log.error("Failed to send UserCreatedEvent for user {}: {}",
                                user.getId(), ex.getMessage());
                    } else {
                        log.info("Successfully send UserCreatedEvent for user {} to {}",
                                user.getId(), USER_CREATED_TOPIC);
                    }
                });
    }

    private AuthResponse generateAuthResponse(User user) {
        String accessToken = jwtService.generateAccessToken(user);
        RefreshToken refreshToken = createRefreshToken(user);

        return AuthResponse.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken.getTokenHash())
                .tokenType("Bearer")
                .expiresInMs(jwtConfig.getAccessTokenExpirationMs())
                .build();
    }

    private RefreshToken createRefreshToken(User user) {
        RefreshToken refreshToken = RefreshToken.builder()
                .user(user)
                .tokenHash(UUID.randomUUID().toString())
                .expiresAt(Instant.now().plusMillis(jwtConfig.getRefreshTokenExpirationMs()))
                .revoked(false)
                .build();
        return refreshTokenRepository.save(refreshToken);
    }
}
