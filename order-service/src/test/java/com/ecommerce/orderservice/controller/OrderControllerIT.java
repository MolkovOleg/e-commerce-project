package com.ecommerce.orderservice.controller;

import com.ecommerce.common.dto.ErrorResponse;
import com.ecommerce.common.security.Role;
import com.ecommerce.orderservice.domain.OrderStatus;
import com.ecommerce.orderservice.dto.CreateOrderRequest;
import com.ecommerce.orderservice.dto.OrderItemRequest;
import com.ecommerce.orderservice.dto.OrderResponse;
import com.ecommerce.orderservice.repository.OrderRepository;
import com.ecommerce.orderservice.repository.OutboxMessageRepository;
import com.ecommerce.orderservice.support.FakeInventoryGrpcService;
import com.ecommerce.orderservice.support.FakeProductCatalogDispatcher;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessServerBuilder;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "outbox.scheduler.fixed-delay=9999999"
)
@Testcontainers
class OrderControllerIT {

    private static final String GRPC_SERVER_NAME = "order-controller-it-inventory";
    private static final FakeInventoryGrpcService GRPC_SERVICE = new FakeInventoryGrpcService();
    private static final MockWebServer PRODUCT_MOCK_SERVER = startProductMockServer();
    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    private static Server inProcessGrpcServer;
    @Autowired
    private WebTestClient webClient;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private OutboxMessageRepository outboxMessageRepository;

    private static MockWebServer startProductMockServer() {
        try {
            MockWebServer server = new MockWebServer();
            server.setDispatcher(new FakeProductCatalogDispatcher());
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @BeforeAll
    static void startGrpcServer() throws IOException {
        inProcessGrpcServer = InProcessServerBuilder
                .forName(GRPC_SERVER_NAME)
                .directExecutor()
                .addService(GRPC_SERVICE)
                .build()
                .start();
    }

    @AfterAll
    static void stopServers() throws InterruptedException, IOException {
        if (inProcessGrpcServer != null) {
            inProcessGrpcServer.shutdownNow();
            inProcessGrpcServer.awaitTermination(5, TimeUnit.SECONDS);
        }
        PRODUCT_MOCK_SERVER.shutdown();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("grpc.client.inventory-service.address",
                () -> "in-process:" + GRPC_SERVER_NAME);
        registry.add("product.service.url",
                () -> "http://127.0.0.1:" + PRODUCT_MOCK_SERVER.getPort());
    }

    @BeforeEach
    void setUp() {
        outboxMessageRepository.deleteAll();
        orderRepository.deleteAll();
        GRPC_SERVICE.reset();
    }

    @Test
    @DisplayName("Полный HTTP-цикл: POST /orders -> GET -> /pay -> /ship (RBAC) -> /complete (RBAC)")
    void shouldExecuteFullOrderLifecycleWithRbacOverHttp() {
        UUID userId = UUID.randomUUID();
        UUID strangerId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 2, null)
        ));

        // 1. Создание заказа -> 201 Created
        OrderResponse created = webClient.post()
                .uri("/api/v1/orders")
                .header("X-User-Id", userId.toString())
                .header("X-User-Email", "buyer@example.com")
                .bodyValue(request)
                .exchange()
                .expectStatus().isCreated()
                .expectBody(OrderResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(created).isNotNull();
        assertThat(created.status()).isEqualTo(OrderStatus.RESERVED);
        assertThat(created.totalAmount()).isEqualByComparingTo("3000.00");

        // 2. Получение заказа владельца -> 200; чужим пользователям -> 404
        webClient.get()
                .uri("/api/v1/orders/{orderId}", created.id())
                .header("X-User-Id", userId.toString())
                .exchange()
                .expectStatus().isOk()
                .expectBody(OrderResponse.class)
                .value(res -> assertThat(res.id()).isEqualTo(created.id()));

        webClient.get()
                .uri("/api/v1/orders/{orderId}", created.id())
                .header("X-User-Id", strangerId.toString())
                .exchange()
                .expectStatus().isNotFound();

        // 3. Пагинация истории заказов
        webClient.get()
                .uri("/api/v1/orders?page=0&size=5")
                .header("X-User-Id", userId.toString())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.totalElements").isEqualTo(1)
                .jsonPath("$.content[0].id").isEqualTo(created.id().toString());

        // 4. Оплата владельцем -> PAID; повторная оплата -> 409 Conflict
        webClient.post()
                .uri("/api/v1/orders/{orderId}/pay", created.id())
                .header("X-User-Id", userId.toString())
                .exchange()
                .expectStatus().isOk()
                .expectBody(OrderResponse.class)
                .value(res -> assertThat(res.status()).isEqualTo(OrderStatus.PAID));

        webClient.post()
                .uri("/api/v1/orders/{orderId}/pay", created.id())
                .header("X-User-Id", userId.toString())
                .exchange()
                .expectStatus().isEqualTo(409);

        // 5. Отгрузка: ROLE_USER -> 403, ROLE_MANGER -> 200 SHIPPED
        webClient.post()
                .uri("/api/v1/orders/{orderId}/ship", created.id())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .exchange()
                .expectStatus().isForbidden();

        webClient.post()
                .uri("/api/v1/orders/{orderId}/ship", created.id())
                .header("X-User-Roles", Role.ROLE_MANAGER.toString())
                .exchange()
                .expectStatus().isOk()
                .expectBody(OrderResponse.class)
                .value(res -> assertThat(res.status()).isEqualTo(OrderStatus.SHIPPED));

        // 6. Завершение: ROLE_USER -> 403, ROLE_MANAGER -> 200 COMPLETED
        webClient.post()
                .uri("/api/v1/orders/{orderId}/complete", created.id())
                .header("X-User-Roles", Role.ROLE_USER.toString())
                .exchange()
                .expectStatus().isForbidden();

        webClient.post()
                .uri("/api/v1/orders/{orderId}/complete", created.id())
                .header("X-User-Roles", Role.ROLE_MANAGER.toString())
                .exchange()
                .expectStatus().isOk()
                .expectBody(OrderResponse.class)
                .value(res -> assertThat(res.status()).isEqualTo(OrderStatus.COMPLETED));

        assertThat(GRPC_SERVICE.getCommittedOrderIds()).containsExactly(created.id().toString());

        // 7. Отмена уже завершенного заказа -> 409 Conflict
        webClient.post()
                .uri("/api/v1/orders/{orderId}/cancel?reason=late", created.id())
                .header("X-User-Id", userId.toString())
                .exchange()
                .expectStatus().isEqualTo(409);
    }

    @Test
    @DisplayName("Отмена заказа через HTTP POST /cancel и обработка ошибок валидации, каталога и склада")
    void shouldCancelOrderAndMapErrorsCorrectly() {
        UUID userId = UUID.randomUUID();

        // Создание и отмена заказа -> CANCELLED
        OrderResponse created = webClient.post()
                .uri("/api/v1/orders")
                .header("X-User-Id", userId.toString())
                .bodyValue(new CreateOrderRequest(List.of(
                        new OrderItemRequest("SKU-100", 1, null)
                )))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(OrderResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(created).isNotNull();

        webClient.post()
                .uri("/api/v1/orders/{orderId}/cancel?reason=Changed+mind", created.id())
                .header("X-User-Id", userId.toString())
                .exchange()
                .expectStatus().isOk()
                .expectBody(OrderResponse.class)
                .value(res -> {
                    assertThat(res.status()).isEqualTo(OrderStatus.CANCELLED);
                    assertThat(res.cancelReason()).isEqualTo("Changed mind");
                });

        // Пустой список позиций товара
        webClient.post()
                .uri("/api/v1/orders")
                .header("X-User-Id", userId.toString())
                .bodyValue(new CreateOrderRequest(List.of()))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(ErrorResponse.class)
                .value(err -> assertThat(err.validationErrors()).containsKey("items"));

        // Превышение MAX_ORDER_AMOUNT
        webClient.post()
                .uri("/api/v1/orders")
                .header("X-User-Id", userId.toString())
                .bodyValue(new CreateOrderRequest(List.of(
                        new OrderItemRequest("SKU-EXPENSIVE", 2, null)
                )))
                .exchange()
                .expectStatus().isBadRequest();

        // Неопубликованный (DRAFT) / отсутствующий товар -> 404 Not Found
        webClient.post()
                .uri("/api/v1/orders")
                .header("X-User-Id", userId.toString())
                .bodyValue(new CreateOrderRequest(List.of(
                        new OrderItemRequest("SKU-DRAFT", 1, null)
                )))
                .exchange()
                .expectStatus().isNotFound();

        // Невалидная цена (0.00) от product-service или 503 от product-service -> 503 Service Unavailable
        webClient.post()
                .uri("/api/v1/orders")
                .header("X-User-Id", userId.toString())
                .bodyValue(new CreateOrderRequest(List.of(
                        new OrderItemRequest("SKU-ZERO-PRICE", 1, null)
                )))
                .exchange()
                .expectStatus().isEqualTo(503);

        // Падение inventory-service по gRPC -> 503 Service Unavailable
        GRPC_SERVICE.setReserveError(Status.UNAVAILABLE);
        webClient.post()
                .uri("/api/v1/orders")
                .header("X-User-Id", userId.toString())
                .bodyValue(new CreateOrderRequest(List.of(
                        new OrderItemRequest("SKU-100", 1, null)
                )))
                .exchange()
                .expectStatus().isEqualTo(503);
    }

}
