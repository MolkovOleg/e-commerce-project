package com.ecommerce.inventoryservice.controller;

import com.ecommerce.common.dto.ErrorResponse;
import com.ecommerce.inventoryservice.dto.InventoryResponse;
import com.ecommerce.inventoryservice.dto.ReplenishStockRequest;
import com.ecommerce.inventoryservice.repository.InventoryRepository;
import com.ecommerce.inventoryservice.repository.StockReservationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "grpc.server.port=0"
)
@Testcontainers
class InventoryControllerIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @Autowired
    InventoryRepository inventoryRepository;
    @Autowired
    StockReservationRepository stockReservationRepository;
    @Autowired
    private WebTestClient webClient;

    @BeforeEach
    void setUp() {
        stockReservationRepository.deleteAll();
        inventoryRepository.deleteAll();
    }

    @Test
    @DisplayName("RBAC и валидация: пополнение доступно только MANAGER/ADMIN, невалидный запрос -> 400")
    void shouldEnforceRbacAndValidateReplenishRequests() {
        ReplenishStockRequest request = new ReplenishStockRequest(
                "SKU-RBAC-1", 10
        );

        webClient.post()
                .uri("/api/v1/inventory/replenish")
                .bodyValue(request)
                .exchange()
                .expectStatus().isForbidden();

        webClient.post()
                .uri("/api/v1/inventory/replenish")
                .header("X-User-Roles", "ROLE_USER")
                .bodyValue(request)
                .exchange()
                .expectStatus().isForbidden();

        webClient.post()
                .uri("/api/v1/inventory/replenish")
                .header("X-User-Roles", "ROLE_ADMIN")
                .bodyValue(new ReplenishStockRequest("", 0))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(ErrorResponse.class)
                .value(err -> assertThat(err.validationErrors())
                        .containsKeys("stockId", "quantity"));
    }

    @Test
    @DisplayName("Пополнение склада суммирует остаток, GET /{stockId} возвращает остаток или 404")
    void shouldReplenishAndGetStockAndReturn404WhenNotFound() {
        webClient.post()
                .uri("/api/v1/inventory/replenish")
                .header("X-User-Roles", "ROLE_MANAGER")
                .bodyValue(new ReplenishStockRequest("SKU-1", 20))
                .exchange()
                .expectStatus().isOk()
                .expectBody(InventoryResponse.class)
                .value(res -> {
                    assertThat(res.stockId()).isEqualTo("SKU-1");
                    assertThat(res.quantity()).isEqualTo(20);
                    assertThat(res.availableQuantity()).isEqualTo(20);
                });

        webClient.post()
                .uri("/api/v1/inventory/replenish")
                .header("X-User-Roles", "ROLE_ADMIN")
                .bodyValue(new ReplenishStockRequest("SKU-1", 20))
                .exchange()
                .expectStatus().isOk()
                .expectBody(InventoryResponse.class)
                .value(res -> {
                    assertThat(res.quantity()).isEqualTo(40);
                    assertThat(res.availableQuantity()).isEqualTo(40);
                });

        webClient.get()
                .uri("/api/v1/inventory/{stockId}", "SKU-1")
                .exchange()
                .expectStatus().isOk()
                .expectBody(InventoryResponse.class)
                .value(res -> {
                    assertThat(res.quantity()).isEqualTo(40);
                    assertThat(res.reservedQuantity()).isZero();
                    assertThat(res.availableQuantity()).isEqualTo(40);
                });

        webClient.get()
                .uri("/api/v1/inventory/{stockId}", "SKU-MISS")
                .exchange()
                .expectStatus().isNotFound();
    }
}
