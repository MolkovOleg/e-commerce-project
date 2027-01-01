package com.ecommerce.apigateway.filter;

import com.ecommerce.apigateway.security.JwtValidator;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class JwtAuthenticationFilterTest {

    private static final String SECRET = "kgy0iUhUm9BkRXwFrw8ksMpP5TmT3tE/o92K2Kjj6ys=";

    private JwtAuthenticationFilter filter;
    private SecretKey signingKey;

    @BeforeEach
    void setUp() {
        JwtValidator jwtValidator = new JwtValidator(SECRET);
        this.filter = new JwtAuthenticationFilter(jwtValidator);
        this.signingKey = Keys.hmacShaKeyFor(Base64.getDecoder().decode(SECRET));
    }

    @Test
    @DisplayName("Публичный путь /api/v1/auth/login: пропускает без JWT и срезает спаминговые X-User-* заголовки")
    void shouldStripSpoofedHeadersOnPublicAuthPath() {
        MockServerHttpRequest request = MockServerHttpRequest.post("/api/v1/auth/login")
                .header(JwtAuthenticationFilter.USER_ID_HEADER, "fake-user")
                .header(JwtAuthenticationFilter.USER_ROLES_HEADER, "ROLE_ADMIN")
                .header(JwtAuthenticationFilter.USER_EMAIL_HEADER, "fake@mail.com")
                .build();

        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        GatewayFilterChain chain = ex -> {
            forwarded.set(ex);
            return Mono.empty();
        };

        filter.filter(exchange, chain).block();

        assertThat(forwarded.get()).isNotNull();
        HttpHeaders headers = forwarded.get().getRequest().getHeaders();
        assertThat(headers.containsKey(JwtAuthenticationFilter.USER_ID_HEADER)).isFalse();
        assertThat(headers.containsKey(JwtAuthenticationFilter.USER_EMAIL_HEADER)).isFalse();
        assertThat(headers.containsKey(JwtAuthenticationFilter.USER_ROLES_HEADER)).isFalse();
    }

    @Test
    @DisplayName("Публичный каталог GET /api/v1/products: пропускает гостя без токена")
    void shouldAllowAnonymousGetProducts() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/products")
                .header(JwtAuthenticationFilter.USER_ROLES_HEADER, "ROLE_ADMIN")
                .build();

        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        filter.filter(exchange, ex -> {
            forwarded.set(ex);
            return Mono.empty();
        }).block();

        assertThat(forwarded.get()).isNotNull();
        assertThat(forwarded.get().getRequest().getHeaders()
                .containsKey(JwtAuthenticationFilter.USER_ROLES_HEADER)).isFalse();
    }

    @Test
    @DisplayName("Создание товара POST /api/v1/products без токена -> 401 Unauthorized")
    void shouldRejectUnauthenticatedPostProducts() {
        MockServerHttpRequest request = MockServerHttpRequest.post("/api/v1/products").build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        filter.filter(exchange, ex -> Mono.empty()).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("Защищённый путь с валидным JWT: перезаписывает спаминг и инжектирует реальные X-User-*")
    void shouldInjectVerifiedHeadersFromJwtAndOverwriteSpoofed() {
        String token = Jwts.builder()
                .subject("real@example.com")
                .claim("userId", "user-123")
                .claim("roles", List.of("ROLE_USER", "ROLE_MANAGER"))
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(signingKey)
                .compact();

        MockServerHttpRequest request = MockServerHttpRequest.post("/api/v1/orders")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header(JwtAuthenticationFilter.USER_ID_HEADER, "spam-id")
                .header(JwtAuthenticationFilter.USER_ROLES_HEADER, "ROLE_ADMIN")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        filter.filter(exchange, ex -> {
            forwarded.set(ex);
            return Mono.empty();
        }).block();

        assertThat(forwarded.get()).isNotNull();
        HttpHeaders headers = forwarded.get().getRequest().getHeaders();
        assertThat(headers.getFirst(JwtAuthenticationFilter.USER_ID_HEADER)).isEqualTo("user-123");
        assertThat(headers.getFirst(JwtAuthenticationFilter.USER_EMAIL_HEADER)).isEqualTo("real@example.com");
        assertThat(headers.getFirst(JwtAuthenticationFilter.USER_ROLES_HEADER))
                .isEqualTo("ROLE_USER, ROLE_MANAGER");
    }

    @Test
    @DisplayName("Токен без userId на защищённом пути отклоняется с 401")
    void shouldRejectTokenWithoutUserIdOnProtectedPath() {
        String tokenWithoutUserId = Jwts.builder()
                .subject("real@example.com")
                .claim("roles", List.of("ROLE_USER"))
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(signingKey)
                .compact();

        MockServerHttpRequest request = MockServerHttpRequest.post("/api/v1/orders")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenWithoutUserId)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        filter.filter(exchange, ex -> Mono.empty()).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("Preflight OPTIONS запрос пропускается без токена")
    void shouldAllowCorsPreflightOptionsWithoutToken() {
        MockServerHttpRequest request = MockServerHttpRequest
                .method(HttpMethod.OPTIONS, "/api/v1/orders")
                .header(JwtAuthenticationFilter.USER_ROLES_HEADER, "ROLE_ADMIN")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        filter.filter(exchange, ex -> {
            forwarded.set(ex);
            return Mono.empty();
        }).block();

        assertThat(forwarded.get()).isNotNull();
        assertThat(forwarded.get().getRequest().getHeaders()
                .containsKey(JwtAuthenticationFilter.USER_ROLES_HEADER)).isFalse();

    }
}
