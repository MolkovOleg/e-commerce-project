package com.ecommerce.orderservice.grpc;

import com.ecommerce.common.exception.ServiceUnavailableException;
import com.ecommerce.common.grpc.inventory.CheckStockRequest;
import com.ecommerce.common.grpc.inventory.CheckStockResponse;
import com.ecommerce.common.grpc.inventory.CommitStockRequest;
import com.ecommerce.common.grpc.inventory.CommitStockResponse;
import com.ecommerce.common.grpc.inventory.InventoryServiceGrpc;
import com.ecommerce.common.grpc.inventory.ReleaseStockRequest;
import com.ecommerce.common.grpc.inventory.ReleaseStockResponse;
import com.ecommerce.common.grpc.inventory.ReserveStockRequest;
import com.ecommerce.common.grpc.inventory.ReserveStockResponse;
import com.ecommerce.common.grpc.inventory.StockItem;
import com.ecommerce.orderservice.domain.OrderItem;
import io.grpc.StatusRuntimeException;
import lombok.extern.slf4j.Slf4j;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class InventoryGrpcClient {

    private static final long DEFAULT_TIMEOUT_SECONDS = 3;

    @GrpcClient("inventory-service")
    private InventoryServiceGrpc.InventoryServiceBlockingStub stub;

    /**
     * Проверка наличия товара на складе
     */
    public boolean checkStock(String stockId) {
        log.debug("gRPC Client: CheckStock for stockId={}", stockId);
        try {
            CheckStockRequest request = CheckStockRequest.newBuilder()
                    .setStockId(stockId)
                    .build();

            CheckStockResponse response = stub
                    .withDeadlineAfter(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .checkStock(request);

            return response.getInStock();
        } catch (StatusRuntimeException ex) {
            log.error("gRPC Client: CheckStock for stockId={}, status={} failed: ", stockId, ex.getStatus());
            return false;
        }
    }

    /**
     * Атомарное резервирование позиции товара на складе.
     * Возвращает false только при бизнес-отказе (нехватке остатка);
     * при сетевых сбоях и таймаутах пробрасывает ServiceUnavailableException (503 Service Unavailable),
     * чтобы не маскировать падение inventory-service под отсутствие товара.
     */
    public boolean reserveStock(String orderId, List<OrderItem> items) {
        log.info("gRPC Client: Reserve orderId={}, itemsCount={}", orderId, items.size());

        List<StockItem> protoItems = items.stream()
                .map(item -> StockItem.newBuilder()
                        .setStockId(item.getStockId())
                        .setQuantity(item.getQuantity())
                        .build())
                .toList();

        ReserveStockRequest request = ReserveStockRequest.newBuilder()
                .setOrderId(orderId)
                .addAllItems(protoItems)
                .build();

        try {
            ReserveStockResponse response = stub
                    .withDeadlineAfter(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .reserveStock(request);

            if (!response.getSuccess()) {
                log.warn("gRPC Client: Stock reservation rejected for orderId={}, message={}",
                        orderId, response.getMessage());
            }

            return response.getSuccess();
        } catch (StatusRuntimeException ex) {
            log.error("gRPC Client: ReserveStock error for orderId={}, status={}", orderId, ex.getStatus());
            throw new ServiceUnavailableException("Inventory service is unavailable: " + ex.getStatus().getCode(), ex);
        }
    }

    /**
     * Финальное списание резерва со склада при завершении заказа (COMPLETED).
     * - При бизнес-отказе (нет активной брони) -> IllegalStateException (409 Conflict)
     * - При сетевом сбое / таймауте -> ServiceUnavailableException (503 Service Unavailable)
     * В обоих случаях заказ остается в статусе SHIPPED для безопасного повтора.
     */
    public void commitStock(String orderId) {
        log.info("gRPC Client: Committing stock for orderId={}", orderId);

        CommitStockRequest request = CommitStockRequest.newBuilder()
                .setOrderId(orderId)
                .build();

        try {
            CommitStockResponse response = stub
                    .withDeadlineAfter(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .commitStock(request);

            if (!response.getSuccess()) {
                log.error("gRPC Client: CommitStock rejected for orderId={}, message={}",
                        orderId, response.getMessage());
                throw new IllegalStateException(
                        "Cannot commit stock for orderId=" + orderId + ": " + response.getMessage());
            }

            log.info("gRPC Client: Stock committed successfully for orderId={}", orderId);
        } catch (StatusRuntimeException ex) {
            log.error("gRPC Client: CommitStock error for orderId={}, status={}", orderId, ex.getStatus());
            throw new ServiceUnavailableException(
                    "Inventory service is unavailable during CommitStock: " + ex.getStatus().getCode(), ex);
        }
    }

    /**
     * SAGA-компенсация: снятие резерва по заказу.
     * Возвращает true при успешном освобождении и false при ошибке или недоступности склада,
     * чтобы вызывающий сервис мог гарантированно отложить компенсацию в Transactional Outbox.
     */
    public boolean releaseStock(String orderId) {
        log.info("gRPC Client: Releasing stock for orderId={}", orderId);

        ReleaseStockRequest request = ReleaseStockRequest.newBuilder()
                .setOrderId(orderId)
                .build();

        try {
            ReleaseStockResponse response = stub
                    .withDeadlineAfter(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .releaseStock(request);

            if (response.getSuccess()) {
                log.info("gRPC Client: Stock released successfully for orderId={}", orderId);
                return true;
            } else {
                log.error("gRPC Client: Failed to release stock for orderId={}, message={}",
                        orderId, response.getMessage());
                return false;
            }
        } catch (StatusRuntimeException ex) {
            log.error("gRPC Client: Critical error during SAGA ReleaseStock for orderId={}, status={}",
                    orderId, ex.getStatus(), ex);
            return false;
        }
    }
}
