package com.ecommerce.apigateway;

import com.ecommerce.apigateway.filter.JwtAuthenticationFilter;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.crypto.SecretKey;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.cloud.gateway.default-filters[0].name=RequestRateLimiter",
                "spring.cloud.gateway.default-filters[0].args.redis-rate-limiter.replenishRate=1",
                "spring.cloud.gateway.default-filters[0].args.redis-rate-limiter.burstCapacity=5",
                "spring.cloud.gateway.default-filters[0].args.key-resolver=#{@userKeyResolver}"
        }
)
@Testcontainers
class ApiGatewayIT {

    private static final String JWT_SECRET = "kgy0iUhUm9BkRXwFrw8ksMpP5TmT3tE/o92K2Kjj6ys=";
    private static final MockWebServer DOWNSTREAM_MOCK = startDownstreamMock();
    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);
    @Autowired
    private WebTestClient webClient;

    @Autowired
    private ReactiveStringRedisTemplate redisTemplate;

    private static MockWebServer startDownstreamMock() {
        try {
            MockWebServer server = new MockWebServer();
            server.setDispatcher(new Dispatcher() {
                @Override
                public @NotNull MockResponse dispatch(@NotNull RecordedRequest request) {
                    String userId = request.getHeader(JwtAuthenticationFilter.USER_ID_HEADER);
                    String roles = request.getHeader(JwtAuthenticationFilter.USER_ROLES_HEADER);
                    String email = request.getHeader(JwtAuthenticationFilter.USER_EMAIL_HEADER);

                    String json = """
                            {"xUserId":"%s","xUserRoles":"%s","xUserEmail":"%s"}
                            """.formatted(
                            userId != null ? userId : "",
                            roles != null ? roles : "",
                            email != null ? email : ""
                    );
                    return new MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .setBody(json);
                }
            });
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @AfterAll
    static void stopMockServer() throws IOException {
        DOWNSTREAM_MOCK.shutdown();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        String mockBaseUrl = "http://127.0.0.1:" + DOWNSTREAM_MOCK.getPort();
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", redis::getFirstMappedPort);
        registry.add("AUTH_SERVICE_URL", () -> mockBaseUrl);
        registry.add("ORDER_SERVICE_URL", () -> mockBaseUrl);
        registry.add("PRODUCT_SERVICE_URL", () -> mockBaseUrl);
    }

    @BeforeEach
    void setUp() {
        ReactiveRedisConnectionFactory connectionFactory = redisTemplate.getConnectionFactory();
        if (connectionFactory != null) {
            connectionFactory.getReactiveConnection().serverCommands().flushDb().block();
        }
    }

    @Test
    @DisplayName("Защищённые пути: без JWT / с битым JWT -> 401; валидный JWT перезаписывает поддельные X-User-*")
    void shouldRejectUnauthorizedAndOverwriteSpoofedHeadersWithValidJwt() {
        webClient.get()
                .uri("/api/v1/orders/123")
                .exchange()
                .expectStatus().isUnauthorized();

        webClient.get()
                .uri("/api/v1/orders/123")
                .header(HttpHeaders.AUTHORIZATION, "Bearer invalid.jwt.token")
                .exchange()
                .expectStatus().isUnauthorized();

        webClient.post()
                .uri("/api/v1/products")
                .exchange()
                .expectStatus().isUnauthorized();

        String jwt = createToken("real-user-42", "real@example.com", List.of("ROLE_USER", "ROLE_MANAGER"));

        webClient.get()
                .uri("/api/v1/orders/123")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
                .header(JwtAuthenticationFilter.USER_ID_HEADER, "spoofed-hacker-id")
                .header(JwtAuthenticationFilter.USER_ROLES_HEADER, "ROLE_ADMIN")
                .header(JwtAuthenticationFilter.USER_EMAIL_HEADER, "evil@hacker.com")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.xUserId").isEqualTo("real-user-42")
                .jsonPath("$.xUserRoles").isEqualTo("ROLE_USER, ROLE_MANAGER")
                .jsonPath("$.xUserEmail").isEqualTo("real@example.com");
    }

    @Test
    @DisplayName("Публичные пути (/auth/login, GET /products): пропускают без JWT и срезают X-User-*")
    void shouldStripSpoofedHeadersOnPublicPaths() {
        webClient.post()
                .uri("/api/v1/auth/login")
                .header(JwtAuthenticationFilter.USER_ID_HEADER, "spoofed-id")
                .header(JwtAuthenticationFilter.USER_ROLES_HEADER, "ROLE_ADMIN")
                .header(JwtAuthenticationFilter.USER_EMAIL_HEADER, "spoof@evil.com")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.xUserId").isEqualTo("")
                .jsonPath("$.xUserRoles").isEqualTo("")
                .jsonPath("$.xUserEmail").isEqualTo("");

        webClient.get()
                .uri("/api/v1/products/42")
                .header(JwtAuthenticationFilter.USER_ROLES_HEADER, "ROLE_ADMIN")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.xUserRoles").isEqualTo("");
    }

    @Test
    @DisplayName("Redis Rate Limiter: обход через подмену X-User-Id на /login не работает (ограничение по IP -> 429)")
    void shouldEnforceIpRateLimitOnPublicAuthPathEvenWhenUserHeaderChanges() {
        List<Integer> statuses = new ArrayList<>();

        for (int i = 0; i < 10; i++) {
            int status = webClient.post()
                    .uri("/api/v1/auth/login")
                    .header(JwtAuthenticationFilter.USER_ID_HEADER, UUID.randomUUID().toString())
                    .exchange()
                    .returnResult(String.class)
                    .getStatus()
                    .value();
            statuses.add(status);
        }

        assertThat(statuses).contains(HttpStatus.OK.value());
        assertThat(statuses).contains(HttpStatus.TOO_MANY_REQUESTS.value());
    }

    private String createToken(String userId, String email, List<String> roles) {
        SecretKey key = Keys.hmacShaKeyFor(Base64.getDecoder().decode(JWT_SECRET));
        return Jwts.builder()
                .subject(email)
                .claim("userId", userId)
                .claim("roles", roles)
                .expiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(key)
                .compact();
    }
}
