package com.ecommerce.apigateway.config;

import com.ecommerce.apigateway.filter.JwtAuthenticationFilter;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;

@Configuration
public class RateLimiterConfig {

    @Bean
    @Primary
    public KeyResolver userKeyResolver() {
        return exchange -> {

            String path = exchange.getRequest().getURI().getPath();
            HttpMethod method = exchange.getRequest().getMethod();

            // Для публичных путей ключом всегда является IP клиента
            if (JwtAuthenticationFilter.isPublicRequest(method, path)) {
                return Mono.just("ip:" + resolverClientIp(exchange.getRequest().getRemoteAddress()));
            }

            // Для авторизованных запросов используется проверенный X-User-Id
            String userId = exchange.getRequest().getHeaders().getFirst(JwtAuthenticationFilter.USER_ID_HEADER);
            if (userId != null && !userId.isBlank()) {
                return Mono.just("user:" + userId);
            }

            return Mono.just("ip:" + resolverClientIp(exchange.getRequest().getRemoteAddress()));
        };
    }

    private String resolverClientIp(InetSocketAddress remoteAddress) {
        return remoteAddress != null && remoteAddress.getAddress() != null
                ? remoteAddress.getAddress().getHostAddress()
                : "anonymous";
    }
}
