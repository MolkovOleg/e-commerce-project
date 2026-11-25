package com.ecommerce.apigateway.config;

import com.ecommerce.apigateway.filter.JwtAuthenticationFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimiterConfigTest {

    private final KeyResolver keyResolver = new RateLimiterConfig().userKeyResolver();

    @Test
    @DisplayName("На публичном /api/v1/auth/login всегда возвращает IP, игнорируя X-User-Id")
    void shouldUseClientIpForAuthEndpointEvenIfHeaderPresent() {
        MockServerHttpRequest request = MockServerHttpRequest.post("/api/v1/auth/login")
                .remoteAddress(new InetSocketAddress("10.0.0.5", 50000))
                .header(JwtAuthenticationFilter.USER_ID_HEADER, "attacker-random-ip")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        String key = keyResolver.resolve(exchange).block();

        assertThat(key).isEqualTo("ip:10.0.0.5");
    }

    @Test
    @DisplayName("На публичном GET /api/v1/products возвращает IP")
    void shouldUseClientIpForPublicGetProducts() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/products/123")
                .remoteAddress(new InetSocketAddress("192.168.1.10", 50000))
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        String key = keyResolver.resolve(exchange).block();

        assertThat(key).isEqualTo("ip:192.168.1.10");
    }

    @Test
    @DisplayName("На защищённом /api/v1/orders с проверенным X-User-Id возвращает user:<id>")
    void shouldUseUserIdForProtectedEndpoint() {
        MockServerHttpRequest request = MockServerHttpRequest.post("/api/v1/orders")
                .remoteAddress(new InetSocketAddress("10.0.0.5", 50000))
                .header(JwtAuthenticationFilter.USER_ID_HEADER, "user-42")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        String key = keyResolver.resolve(exchange).block();

        assertThat(key).isEqualTo("user:user-42");
    }

    @Test
    @DisplayName("Если remoteAddress нерезолвленный (getAddress() == null) -> возвращает ip:anonymous")
    void shouldReturnAnonymousWhenInetAddressIsUnresolved() {
        MockServerHttpRequest request = MockServerHttpRequest.post("/api/v1/auth/login")
                .remoteAddress(InetSocketAddress.createUnresolved("unknown-host", 50000))
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        String key = keyResolver.resolve(exchange).block();
        assertThat(key).isEqualTo("ip:anonymous");
    }
}
