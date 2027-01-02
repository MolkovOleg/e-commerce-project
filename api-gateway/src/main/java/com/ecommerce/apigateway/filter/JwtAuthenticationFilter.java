package com.ecommerce.apigateway.filter;

import com.ecommerce.apigateway.security.JwtValidator;
import io.jsonwebtoken.Claims;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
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
    private static final String PRODUCTS_PATH_PREFIX = "/api/v1/products";

    private static final List<String> PUBLIC_PATH_PREFIXES = List.of(
            "/api/v1/auth",
            "/actuator",
            "/v3/api-docs",
            "/swagger-ui",
            "/swagger-ui.html"
    );

    private final JwtValidator jwtValidator;

    /**
     * Проверяет, является ли запрос публичным с учетом HTTP-метода
     */
    public static boolean isPublicRequest(HttpMethod method, String path) {
        if (path == null) {
            return false;
        }

        if (HttpMethod.OPTIONS.equals(method)) {
            return true;
        }

        if (PUBLIC_PATH_PREFIXES.stream().anyMatch(prefix -> matchesPrefix(path, prefix))) {
            return true;
        }
        return HttpMethod.GET.equals(method) && matchesPrefix(path, PRODUCTS_PATH_PREFIX);
    }

    private static boolean matchesPrefix(String path, String prefix) {
        return path.equals(prefix) || path.startsWith(prefix + "/");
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
        HttpMethod method = cutRequest.getMethod();
        String authHeader = cutRequest.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);

        // 2. Публичные пути пропускаем дальше только с очищенными заголовками без 401
        // Если передан валидный Bearer JWT - обогащаем X-User-*
        if (isPublicRequest(method, path)) {
            if (StringUtils.hasText(authHeader) && authHeader.startsWith(BEARER_PREFIX)) {
                String token = authHeader.substring(BEARER_PREFIX.length());
                Claims claims = jwtValidator.parseClaimsIfValid(token);
                if (claims != null && StringUtils.hasText(claims.get("userId", String.class))) {
                    return chain.filter(enrichWithUserHeaders(cutExchange, cutRequest, claims));
                }
            }
            return chain.filter(cutExchange);
        }

        // 3. Проверка токена для защищенных путей наличие и валидность Bearer JWT строго обязателен
        if (!StringUtils.hasText(authHeader) || !authHeader.startsWith(BEARER_PREFIX)) {
            log.warn("Missing or invalid Authorization header for path: {}", path);
            return onError(cutExchange);
        }

        String token = authHeader.substring(BEARER_PREFIX.length());
        Claims claims = jwtValidator.parseClaimsIfValid(token);

        if (claims == null || !StringUtils.hasText(claims.get("userId", String.class))) {
            log.warn("Invalid, expired or incomplete JWT token for path: {}", path);
            return onError(cutExchange);
        }

        // 4. Теперь инжектируем проверенные заголовки из подписанного JWT
        return chain.filter(enrichWithUserHeaders(cutExchange, cutRequest, claims));
    }

    private ServerWebExchange enrichWithUserHeaders(
            ServerWebExchange exchange,
            ServerHttpRequest request,
            Claims claims) {

        String userId = claims.get("userId", String.class);
        String email = claims.getSubject();
        List<String> roles = jwtValidator.extractRoles(claims);
        String rolesHeaders = String.join(", ", roles);

        ServerHttpRequest mutatedRequest = request.mutate()
                .header(USER_ID_HEADER, userId)
                .header(USER_EMAIL_HEADER, email != null ? email : "")
                .header(USER_ROLES_HEADER, rolesHeaders)
                .build();

        return exchange.mutate().request(mutatedRequest).build();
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
