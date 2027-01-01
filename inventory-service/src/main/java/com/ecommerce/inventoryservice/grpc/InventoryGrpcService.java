package com.ecommerce.inventoryservice.grpc;

import com.ecommerce.common.grpc.inventory.CheckStockRequest;
import com.ecommerce.common.grpc.inventory.CheckStockResponse;
import com.ecommerce.common.grpc.inventory.CommitStockRequest;
import com.ecommerce.common.grpc.inventory.CommitStockResponse;
import com.ecommerce.common.grpc.inventory.InventoryServiceGrpc;
import com.ecommerce.common.grpc.inventory.ReleaseStockRequest;
import com.ecommerce.common.grpc.inventory.ReleaseStockResponse;
import com.ecommerce.common.grpc.inventory.ReserveStockRequest;
import com.ecommerce.common.grpc.inventory.ReserveStockResponse;
import com.ecommerce.inventoryservice.dto.InventoryResponse;
import com.ecommerce.inventoryservice.service.InventoryService;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.devh.boot.grpc.server.service.GrpcService;

import java.util.NoSuchElementException;

@Slf4j
@GrpcService
@RequiredArgsConstructor
public class InventoryGrpcService extends InventoryServiceGrpc.InventoryServiceImplBase {

    private final InventoryService inventoryService;

    /**
     * Проверка доступности товара по gRPC
     */
    @Override
    public void checkStock(CheckStockRequest request, StreamObserver<CheckStockResponse> responseObserver) {
        String stockId = request.getStockId();
        log.info("gRPC call: CheckStock for stockId={}", stockId);

        try {
            InventoryResponse response = inventoryService.getStock(stockId);
            boolean inStock = response.availableQuantity() > 0;

            CheckStockResponse grpcResponse = CheckStockResponse.newBuilder()
                    .setStockId(stockId)
                    .setAvailableQuantity(response.availableQuantity())
                    .setInStock(inStock)
                    .build();

            responseObserver.onNext(grpcResponse);
            responseObserver.onCompleted();
        } catch (NoSuchElementException ex) {
            log.warn("gRPC CheckStock not found for stockId {}", stockId, ex);
            responseObserver.onError(Status.NOT_FOUND
                    .withDescription(ex.getMessage())
                    .asRuntimeException());
        } catch (Exception ex) {
            log.error("gRPC CheckStock internal error for stockId={}", stockId, ex);
            responseObserver.onError(Status.INTERNAL
                    .withDescription("Failed to check stock: " + ex.getMessage())
                    .asRuntimeException());
        }
    }

    /**
     * Атомарное резервирование товара (с пессимистичной блокировкой)
     * Бизнес отказ (нехватка товара) возвращается как success=false;
     * Все остальные технические сбои отдается понятными ошибками со статусами
     */
    @Override
    public void reserveStock(ReserveStockRequest request, StreamObserver<ReserveStockResponse> responseObserver) {
        String orderId = request.getOrderId();
        log.info("gRPC call: ReserveStock for orderId={}, itemsCount={}", orderId, request.getItemsCount());

        try {
            boolean success = inventoryService.reserveStock(orderId, request.getItemsList());

            ReserveStockResponse grpcResponse = ReserveStockResponse.newBuilder()
                    .setOrderId(orderId)
                    .setSuccess(success)
                    .setMessage(success
                            ? "Stock reserved successfully"
                            : "Insufficient stock or item not found")
                    .build();
            responseObserver.onNext(grpcResponse);
            responseObserver.onCompleted();
        } catch (IllegalArgumentException ex) {
            log.warn("gRPC ReserveStock invalid request for orderId={}: {}", orderId, ex.getMessage());
            responseObserver.onError(Status.INVALID_ARGUMENT
                    .withDescription(ex.getMessage())
                    .asRuntimeException());
        } catch (Exception ex) {
            log.error("gRPC ReserveStock error for orderId={}", orderId, ex);
            Status status = Context.current().isCancelled()
                    ? Status.CANCELLED
                    : Status.INTERNAL;

            responseObserver.onError(status
                    .withDescription("Reservation failed due to internal error: " + ex.getMessage())
                    .withCause(ex)
                    .asRuntimeException());
        }
    }

    /**
     * Финальное списание зарезервированного товара при завершении заказа (COMPLETED).
     * Нарушение бизнес-состояния (нет активной брони) возвращаем как success=false,
     * технические сбои БД - через gRPC onError(INTERNAL)
     */
    @Override
    public void commitStock(CommitStockRequest request, StreamObserver<CommitStockResponse> responseObserver) {
        String orderId = request.getOrderId();
        log.info("gRPC call: CommitStock for orderId={}", orderId);

        try {
            inventoryService.commitStock(orderId);

            CommitStockResponse grpcResponse = CommitStockResponse.newBuilder()
                    .setOrderId(orderId)
                    .setSuccess(true)
                    .setMessage("Stock committed successfully")
                    .build();

            responseObserver.onNext(grpcResponse);
            responseObserver.onCompleted();
        } catch (IllegalStateException ex) {
            log.warn("gRPC CommitStock rejected for orderId={}: {}", orderId, ex.getMessage());
            CommitStockResponse grpcResponse = CommitStockResponse.newBuilder()
                    .setOrderId(orderId)
                    .setSuccess(false)
                    .setMessage(ex.getMessage())
                    .build();

            responseObserver.onNext(grpcResponse);
            responseObserver.onCompleted();
        } catch (Exception ex) {
            log.error("gRPC CommitStock technical error for orderId={}", orderId, ex);
            responseObserver.onError(Status.INTERNAL
                    .withDescription("CommitStock failed due to internal error: " + ex.getMessage())
                    .withCause(ex)
                    .asRuntimeException()
            );
        }
    }

    /**
     * SAGA компенсация: снятие резерва при отмене/сбое.
     * Технические сбои отдаем через onError, чтобы клиент фиксировал их в Outbox
     */
    @Override
    public void releaseStock(ReleaseStockRequest request, StreamObserver<ReleaseStockResponse> responseObserver) {
        String orderId = request.getOrderId();
        log.info("gRPC call: ReleaseStock for orderId={}", orderId);

        try {
            inventoryService.releaseStock(orderId);

            ReleaseStockResponse grpcResponse = ReleaseStockResponse.newBuilder()
                    .setOrderId(orderId)
                    .setSuccess(true)
                    .setMessage("Stock released successfully")
                    .build();

            responseObserver.onNext(grpcResponse);
            responseObserver.onCompleted();
        } catch (Exception ex) {
            log.error("gRPC ReleaseStock error for orderId {}", orderId, ex);

            responseObserver.onError(Status.INTERNAL
                    .withDescription("ReleaseStock failed due to internal error: " + ex.getMessage())
                    .withCause(ex)
                    .asRuntimeException());
        }
    }
}
