package com.ecommerce.apigateway.filter;

import com.ecommerce.apigateway.security.JwtValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter implements GlobalFilter, Ordered {

    public static final String USER_ID_HEADER = "X-User-Id";
    public static final String USER_ROLES_HEADER = "X-User-Roles";
    public static final String USER_EMAIL_HEADER = "X-User-Email";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final List<String> PUBLIC_PATH_PREFIXES = List.of(
            "/api/v1/auth",
            "/actuator",
            "/v3/api-docs",
            "/swagger-ui"
    );

    private final JwtValidator jwtValidator;

    public static boolean isPublicPath(String path) {
        return PUBLIC_PATH_PREFIXES.stream().anyMatch(path::startsWith);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {

        // 1. Срезаем входящие заголовки от внешнего ключа
        ServerHttpRequest cutRequest = exchange.getRequest().mutate()
                .headers(httpHeaders -> {
                    httpHeaders.remove(USER_ID_HEADER);
                    httpHeaders.remove(USER_ROLES_HEADER);
                    httpHeaders.remove(USER_EMAIL_HEADER);
                })
                .build();

        ServerWebExchange cutExchange = exchange.mutate().request(cutRequest).build();
        String path = cutRequest.getURI().getPath();

        // 2. Публичные пути пропускаем дальше только с очищенными заголовками
        if (isPublicPath(path)) {
            return chain.filter(cutExchange);
        }

        // 3. Проверка токена для защищенных путей
        String authHeader = cutRequest.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (!StringUtils.hasText(authHeader) || !authHeader.startsWith(BEARER_PREFIX)) {
            log.warn("Missing or invalid Authorization header for path: {}", path);
            return onError(cutExchange);
        }

        String token = authHeader.substring(BEARER_PREFIX.length());

        if (!jwtValidator.isTokenValid(token)) {
            log.warn("Invalid or expired JWT token for path: {}", path);
            return onError(cutExchange);
        }

        String userId = jwtValidator.extractUserId(token);
        String email = jwtValidator.extractEmail(token);
        List<String> roles = jwtValidator.extractRoles(token);
        String rolesHeader = roles != null ? String.join(", ", roles) : "";

        // 4. Теперь инжектируем проверенные заголовки из подписанного JWT
        ServerHttpRequest mutatedRequest = cutRequest.mutate()
                .header(USER_ID_HEADER, userId != null ? userId : "")
                .header(USER_EMAIL_HEADER, email != null ? email : "")
                .header(USER_ROLES_HEADER, rolesHeader)
                .build();

        return chain.filter(cutExchange.mutate().request(mutatedRequest).build());
    }

    private Mono<Void> onError(ServerWebExchange exchange) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        return response.setComplete();
    }

    @Override
    public int getOrder() {
        return -100;
    }
}
