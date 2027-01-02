package com.ecommerce.productservice.controller;

import com.ecommerce.common.dto.ErrorResponse;
import com.ecommerce.productservice.domain.ProductStatus;
import com.ecommerce.productservice.dto.ProductCreateRequest;
import com.ecommerce.productservice.dto.ProductResponse;
import com.ecommerce.productservice.dto.ProductUpdateRequest;
import com.ecommerce.productservice.repository.ProductRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ProductControllerIT {

    @Container
    @ServiceConnection
    static MongoDBContainer mongo = new MongoDBContainer("mongo:7.0");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @Autowired
    private WebTestClient webClient;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", redis::getFirstMappedPort);
    }

    @BeforeEach
    void setUp() {
        productRepository.deleteAll();
        RedisConnectionFactory connectionFactory = redisTemplate.getConnectionFactory();
        if (connectionFactory != null) {
            try (RedisConnection connection = connectionFactory.getConnection()) {
                connection.serverCommands().flushDb();
            }
        }
    }

    @Test
    @DisplayName("RBAC и валидация DTO: ROLE_USER получает 403 на управление товарами, невалидный DTO -> 400")
    void shouldEnforceRbacAndValidateDTOs() {
        ProductCreateRequest createRequest = new ProductCreateRequest(
                "MacBook Pro",
                "M4 Laptop",
                "Laptop",
                new BigDecimal("2500.00"),
                Map.of("RAM", "16GB"),
                List.of("img1.png")
        );

        // Обычный покупатель (ROLE_USER) не может создавать товары -> 403
        webClient.post()
                .uri("/api/v1/products")
                .header("X-User-Roles", "ROLE_USER")
                .bodyValue(createRequest)
                .exchange()
                .expectStatus().isForbidden();

        // Создаем товар как ROLE_MANGER -> 201 DRAFT
        ProductResponse created = createProductAsManager(createRequest);
        assertThat(created.status()).isEqualTo(ProductStatus.DRAFT);

        // ROLE_USER не может обновлять, менять статус и удалять -> 403
        ProductUpdateRequest updateRequest = new ProductUpdateRequest(
                "MacBook Pro Max",
                "Updated",
                "laptops",
                new BigDecimal("2999.00"),
                Map.of("ram", "32GB"),
                List.of("img2.png")
        );

        webClient.put()
                .uri("/api/v1/products/{id}", created.id())
                .header("X-User-Roles", "ROLE_USER")
                .bodyValue(updateRequest)
                .exchange()
                .expectStatus().isForbidden();

        webClient.patch()
                .uri("/api/v1/products/{id}/status?status=PUBLISHED", created.id())
                .header("X-User-Roles", "ROLE_USER")
                .exchange()
                .expectStatus().isForbidden();

        webClient.delete()
                .uri("/api/v1/products/{id}", created.id())
                .header("X-User-Roles", "ROLE_USER")
                .exchange()
                .expectStatus().isForbidden();

        // Невалидный запрос от ROLE_ADMIN -> 400 с validationErrors
        webClient.post()
                .uri("/api/v1/products")
                .header("X-User-Roles", "ROLE_ADMIN")
                .bodyValue(new ProductCreateRequest("", "", "", new BigDecimal("-10"), null, null))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(ErrorResponse.class)
                .value(err -> assertThat(err.validationErrors())
                        .containsKeys("name", "category", "price"));
    }

    @Test
    @DisplayName("Независимые фильтры каталога (category, minPrice, maxPrice) и скрытие DRAFT")
    void shouldFilterCatalogIndependentlyAndHideDraftProducts() {
        ProductResponse phoneCheap = createProductAsManager(new ProductCreateRequest(
                "Pixel 8a",
                "Budget Google phone",
                "phones",
                new BigDecimal("500.00"),
                null,
                null
        ));

        ProductResponse phoneFlagship = createProductAsManager(new ProductCreateRequest(
                "iPhone 16 Pro",
                "Apple flagship phone",
                "phones",
                new BigDecimal("1200.00"),
                null,
                null
        ));

        ProductResponse laptop = createProductAsManager(new ProductCreateRequest(
                "ThinkPad X1",
                "Business laptop",
                "laptops",
                new BigDecimal("2500.00"),
                null,
                null
        ));

        ProductResponse computer = createProductAsManager(new ProductCreateRequest(
                "Asus TUF",
                "Gaming laptop",
                "Computer",
                new BigDecimal("5500.00"),
                null,
                null
        ));

        publishProduct(phoneCheap.id());
        publishProduct(phoneFlagship.id());
        publishProduct(laptop.id());

        // 1. Без фильтров -> все 3 PUBLISHED товара (DRAFT скрыт)
        webClient.get()
                .uri("/api/v1/products")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.totalElements").isEqualTo(3);

        // 2. Только ?category=phones -> 2 телефона
        webClient.get()
                .uri("/api/v1/products?category=phones")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.totalElements").isEqualTo(2);

        // 3. Только ?minPrice=1000 -> iPhone 16 Pro (1200) и ThinkPad X1 (2500)
        webClient.get()
                .uri("/api/v1/products?minPrice=1000")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.totalElements").isEqualTo(2);

        // 4. Только ?maxPrice=1000 -> Pixel 8a (500)
        webClient.get()
                .uri("/api/v1/products?maxPrice=1000")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.totalElements").isEqualTo(1);

        // 5. Комбинация всех трех фильтров
        webClient.get()
                .uri("/api/v1/products?category=phones&minPrice=1000&maxPrice=2000")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.totalElements").isEqualTo(1)
                .jsonPath("$.content[0].id").isEqualTo(phoneFlagship.id());

        // 6. Некорректный диапазон minPrice > maxPrice -> 400 Bad Request
        webClient.get()
                .uri("/api/v1/products?minPrice=2000&maxPrice=1000")
                .exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    @DisplayName("Скрытие DRAFT/ARCHIVED в /search и /{id}, работа Redis Cache-Aside и @CacheEvict")
    void shouldHideUnpublishedInSearchAndCardAndEvictRedisCacheOnUpdateAndDelete() {
        ProductResponse published = createProductAsManager(new ProductCreateRequest(
                "Galaxy S25",
                "Samsung Galaxy smartphone",
                "phones",
                new BigDecimal("1100.00"),
                null,
                null
        ));
        ProductResponse draft = createProductAsManager(new ProductCreateRequest(
                "Galaxy Z Draft",
                "Unreleased Galaxy prototype",
                "phones",
                new BigDecimal("1900.00"),
                null,
                null
        ));

        publishProduct(published.id());

        // DRAFT не отдается ни по /{id}, ни в /search
        webClient.get()
                .uri("/api/v1/products/{id}", draft.id())
                .exchange()
                .expectStatus().isNotFound();

        webClient.get()
                .uri("/api/v1/products/search?text=Galaxy")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.totalElements").isEqualTo(1)
                .jsonPath("$.content[0].id").isEqualTo(published.id());

        // GET /{id} кеширует карточку в Redis (ключ products::<id>)
        webClient.get()
                .uri("/api/v1/products/{id}", published.id())
                .exchange()
                .expectStatus().isOk()
                .expectBody(ProductResponse.class)
                .value(res -> assertThat(res.price()).isEqualByComparingTo("1100.00"));

        assertThat(redisTemplate.hasKey("products::" + published.id())).isTrue();

        // PUT /{id} обновляет товар и сбрасывает кэш в Redis (@CacheEvict)
        webClient.put()
                .uri("/api/v1/products/{id}", published.id())
                .header("X-User-Roles", "ROLE_ADMIN")
                .bodyValue(new ProductUpdateRequest(
                        "Galaxy S25 Ultra",
                        "Updated",
                        "phones",
                        new BigDecimal("1350.00"),
                        null,
                        null
                ))
                .exchange()
                .expectStatus().isOk()
                .expectBody(ProductResponse.class)
                .value(res -> assertThat(res.price()).isEqualByComparingTo("1350.00"));

        // Повторный GET /{id} берет свежую цену и снова кладет в кэш
        webClient.get()
                .uri("/api/v1/products/{id}", published.id())
                .exchange()
                .expectStatus().isOk()
                .expectBody(ProductResponse.class)
                .value(res -> assertThat(res.price()).isEqualByComparingTo("1350.00"));

        assertThat(redisTemplate.hasKey("products::" + published.id())).isTrue();

        // DELETE /{id} архивирует товар и сбрасывает кэш -> после этого GET /{id} отдаёт 404
        webClient.delete()
                .uri("/api/v1/products/{id}", published.id())
                .header("X-User-Roles", "ROLE_ADMIN")
                .exchange()
                .expectStatus().isNoContent();

        assertThat(redisTemplate.hasKey("products::" + published.id())).isFalse();

        webClient.get()
                .uri("/api/v1/products/{id}", published.id())
                .exchange()
                .expectStatus().isNotFound();
    }

    private ProductResponse createProductAsManager(ProductCreateRequest request) {
        return webClient.post()
                .uri("/api/v1/products")
                .header("X-User-Roles", "ROLE_MANAGER")
                .bodyValue(request)
                .exchange()
                .expectStatus().isCreated()
                .expectBody(ProductResponse.class)
                .returnResult()
                .getResponseBody();
    }

    private void publishProduct(String productId) {
        webClient.patch()
                .uri("/api/v1/products/{id}/status?status=PUBLISHED", productId)
                .header("X-User-Roles", "ROLE_MANAGER")
                .exchange()
                .expectStatus().isOk();
    }
}
