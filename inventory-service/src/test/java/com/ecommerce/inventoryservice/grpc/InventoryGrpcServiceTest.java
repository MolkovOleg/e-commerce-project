package com.ecommerce.inventoryservice.grpc;

import com.ecommerce.common.grpc.inventory.CheckStockRequest;
import com.ecommerce.common.grpc.inventory.CheckStockResponse;
import com.ecommerce.common.grpc.inventory.CommitStockRequest;
import com.ecommerce.common.grpc.inventory.CommitStockResponse;
import com.ecommerce.common.grpc.inventory.ReleaseStockRequest;
import com.ecommerce.common.grpc.inventory.ReleaseStockResponse;
import com.ecommerce.common.grpc.inventory.ReserveStockRequest;
import com.ecommerce.common.grpc.inventory.ReserveStockResponse;
import com.ecommerce.common.grpc.inventory.StockItem;
import com.ecommerce.inventoryservice.dto.InventoryResponse;
import com.ecommerce.inventoryservice.service.InventoryService;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.NoSuchElementException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InventoryGrpcServiceTest {

    @Mock
    private InventoryService inventoryService;

    @InjectMocks
    private InventoryGrpcService inventoryGrpcService;

    @Test
    @DisplayName("ReserveStock: успешное резервирование (true) и бизнес-отказ (false)")
    @SuppressWarnings("unchecked")
    void reserveStockShouldReturnSuccessTrueAndFalse() {
        ReserveStockRequest request = ReserveStockRequest.newBuilder()
                .setOrderId("order-ok-1")
                .addItems(StockItem.newBuilder().setStockId("SKU-1").setQuantity(2).build())
                .build();

        when(inventoryService.reserveStock(eq("order-ok-1"), anyList()))
                .thenReturn(true, false);

        StreamObserver<ReserveStockResponse> okObserver = mock(StreamObserver.class);
        inventoryGrpcService.reserveStock(request, okObserver);
        ArgumentCaptor<ReserveStockResponse> okCaptor = ArgumentCaptor.forClass(ReserveStockResponse.class);
        verify(okObserver).onNext(okCaptor.capture());
        verify(okObserver).onCompleted();
        assertThat(okCaptor.getValue().getSuccess()).isTrue();

        StreamObserver<ReserveStockResponse> failObserver = mock(StreamObserver.class);
        inventoryGrpcService.reserveStock(request, failObserver);
        ArgumentCaptor<ReserveStockResponse> failCaptor = ArgumentCaptor.forClass(ReserveStockResponse.class);
        verify(failObserver).onNext(failCaptor.capture());
        verify(failObserver).onCompleted();
        assertThat(failCaptor.getValue().getSuccess()).isFalse();
    }

    @Test
    @DisplayName("ReserveStock: отмена клиентского gRPC Context отдаёт Status.CANCELLED")
    @SuppressWarnings("unchecked")
    void reserveStockShouldReturnCancelledWhenContextIsCancelled() {
        ReserveStockRequest request = ReserveStockRequest.newBuilder()
                .setOrderId("order-cancel-1")
                .addItems(StockItem.newBuilder().setStockId("SKU-1").setQuantity(1).build())
                .build();

        when(inventoryService.reserveStock(anyString(), anyList()))
                .thenThrow(new IllegalStateException("gRPC call was cancelled"));

        StreamObserver<ReserveStockResponse> observer = mock(StreamObserver.class);

        try (Context.CancellableContext cancellable = Context.current().withCancellation()) {
            cancellable.cancel(null);
            cancellable.run(() -> inventoryGrpcService.reserveStock(request, observer));
        }

        ArgumentCaptor<Throwable> errorCaptor = ArgumentCaptor.forClass(Throwable.class);
        verify(observer).onError(errorCaptor.capture());
        assertThat(((StatusRuntimeException) errorCaptor.getValue()).getStatus().getCode())
                .isEqualTo(Status.Code.CANCELLED);
    }

    @Test
    @DisplayName("ReserveStock: технический сбой БД отдается через gRPC onError(INTERNAL)")
    @SuppressWarnings("unchecked")
    void reserveStockShouldReturnGrpcErrorWhenServiceThrowsException() {
        ReserveStockRequest request = ReserveStockRequest.newBuilder()
                .setOrderId("order-err-1")
                .addItems(StockItem.newBuilder().setStockId("SKU-1").setQuantity(2).build())
                .build();

        StreamObserver<ReserveStockResponse> observer = mock(StreamObserver.class);

        when(inventoryService.reserveStock(anyString(), anyList()))
                .thenThrow(new RuntimeException("PostgreSQL connection close"));

        inventoryGrpcService.reserveStock(request, observer);

        ArgumentCaptor<Throwable> errorCaptor = ArgumentCaptor.forClass(Throwable.class);
        verify(observer).onError(errorCaptor.capture());
        verify(observer, never()).onNext(any());

        assertThat(errorCaptor.getValue()).isInstanceOf(StatusRuntimeException.class);
        StatusRuntimeException statusEx = (StatusRuntimeException) errorCaptor.getValue();
        assertThat(statusEx.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    }

    @Test
    @DisplayName("CommitStock: успешное списание отдаёт success=true и завершает вызов")
    @SuppressWarnings("unchecked")
    void commitStockShouldReturnSuccessTrueWhenCommitted() {
        CommitStockRequest request = CommitStockRequest.newBuilder()
                .setOrderId("order-commit-ok")
                .build();

        StreamObserver<CommitStockResponse> observer = mock(StreamObserver.class);

        inventoryGrpcService.commitStock(request, observer);

        ArgumentCaptor<CommitStockResponse> responseCaptor =
                ArgumentCaptor.forClass(CommitStockResponse.class);
        verify(observer).onNext(responseCaptor.capture());
        verify(observer).onCompleted();
        verify(observer, never()).onError(any());

        assertThat(responseCaptor.getValue().getOrderId()).isEqualTo("order-commit-ok");
        assertThat(responseCaptor.getValue().getSuccess()).isTrue();
    }

    @Test
    @DisplayName("CommitStock: IllegalStateException (нет брони) отдаётся как бизнес-отказ success=false")
    @SuppressWarnings("unchecked")
    void commitStockShouldReturnFalseWhenIllegalStateException() {
        CommitStockRequest request = CommitStockRequest.newBuilder()
                .setOrderId("order-commit-missing")
                .build();

        StreamObserver<CommitStockResponse> observer = mock(StreamObserver.class);

        doThrow(new IllegalStateException("No active RESERVED stock"))
                .when(inventoryService).commitStock("order-commit-missing");

        inventoryGrpcService.commitStock(request, observer);

        ArgumentCaptor<CommitStockResponse> responseCaptor =
                ArgumentCaptor.forClass(CommitStockResponse.class);
        verify(observer).onNext(responseCaptor.capture());
        verify(observer).onCompleted();
        verify(observer, never()).onError(any());

        assertThat(responseCaptor.getValue().getSuccess()).isFalse();
        assertThat(responseCaptor.getValue().getMessage()).contains("No active RESERVED stock");
    }

    @Test
    @DisplayName("CommitStock: технический сбой БД отдаётся через gRPC onError(INTERNAL)")
    @SuppressWarnings("unchecked")
    void commitStockShouldReturnGrpcErrorWhenServiceThrowsTechnicalException() {
        CommitStockRequest request = CommitStockRequest.newBuilder()
                .setOrderId("order-commit-err")
                .build();
        StreamObserver<CommitStockResponse> observer = mock(StreamObserver.class);

        doThrow(new RuntimeException("DB connection lost"))
                .when(inventoryService).commitStock("order-commit-err");

        inventoryGrpcService.commitStock(request, observer);

        ArgumentCaptor<Throwable> errorCaptor =
                ArgumentCaptor.forClass(Throwable.class);
        verify(observer).onError(errorCaptor.capture());
        verify(observer, never()).onNext(any());

        assertThat(errorCaptor.getValue()).isInstanceOf(StatusRuntimeException.class);
        StatusRuntimeException statusEx = (StatusRuntimeException) errorCaptor.getValue();
        assertThat(statusEx.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    }

    @Test
    @DisplayName("ReleaseStock: успешное снятие брони отдаёт success=true")
    @SuppressWarnings("unchecked")
    void releaseStockShouldReturnSuccessTrue() {
        ReleaseStockRequest request = ReleaseStockRequest.newBuilder()
                .setOrderId("order-rel-1")
                .build();
        StreamObserver<ReleaseStockResponse> observer = mock(StreamObserver.class);
        inventoryGrpcService.releaseStock(request, observer);

        ArgumentCaptor<ReleaseStockResponse> captor = ArgumentCaptor.forClass(ReleaseStockResponse.class);
        verify(observer).onNext(captor.capture());
        verify(observer).onCompleted();
        assertThat(captor.getValue().getSuccess()).isTrue();
    }

    @Test
    @DisplayName("ReleaseStock: технический сбой отдается через gRPC onError(INTERNAL)")
    @SuppressWarnings("unchecked")
    void releaseStockShouldReturnGrpcErrorWhenServiceThrowsException() {
        ReleaseStockRequest request = ReleaseStockRequest.newBuilder()
                .setOrderId("order-err-2")
                .build();

        StreamObserver<ReleaseStockResponse> observer = mock(StreamObserver.class);

        doThrow(new RuntimeException("DB lock timeout"))
                .when(inventoryService).releaseStock("order-err-2");

        inventoryGrpcService.releaseStock(request, observer);

        ArgumentCaptor<Throwable> errorCaptor = ArgumentCaptor.forClass(Throwable.class);
        verify(observer).onError(errorCaptor.capture());
        verify(observer, never()).onNext(any());

        assertThat(errorCaptor.getValue()).isInstanceOf(StatusRuntimeException.class);
        StatusRuntimeException statusEx = (StatusRuntimeException) errorCaptor.getValue();
        assertThat(statusEx.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    }

    @Test
    @DisplayName("CheckStock: возвращает доступный остаток и флаг inStock=true/false")
    @SuppressWarnings("unchecked")
    void checkStockShouldReturnAvailableQuantityAndInStockFlag() {
        when(inventoryService.getStock("SKU-IN"))
                .thenReturn(new InventoryResponse(
                        UUID.randomUUID(),
                        "SKU-IN",
                        10,
                        5,
                        5
                ));
        when(inventoryService.getStock("SKU-ZERO"))
                .thenReturn(new InventoryResponse(
                        UUID.randomUUID(),
                        "SKU-ZERO",
                        5,
                        5,
                        0
                ));

        StreamObserver<CheckStockResponse> inStockObserver = mock(StreamObserver.class);
        inventoryGrpcService.checkStock(
                CheckStockRequest.newBuilder().setStockId("SKU-IN").build(),
                inStockObserver
        );

        ArgumentCaptor<CheckStockResponse> inCaptor = ArgumentCaptor.forClass(CheckStockResponse.class);
        verify(inStockObserver).onNext(inCaptor.capture());
        verify(inStockObserver).onCompleted();
        assertThat(inCaptor.getValue().getAvailableQuantity()).isEqualTo(5);
        assertThat(inCaptor.getValue().getInStock()).isTrue();

        StreamObserver<CheckStockResponse> zeroObserver = mock(StreamObserver.class);
        inventoryGrpcService.checkStock(
                CheckStockRequest.newBuilder().setStockId("SKU-ZERO").build(),
                zeroObserver
        );

        ArgumentCaptor<CheckStockResponse> zeroCaptor = ArgumentCaptor.forClass(CheckStockResponse.class);
        verify(zeroObserver).onNext(zeroCaptor.capture());
        verify(zeroObserver).onCompleted();
        assertThat(zeroCaptor.getValue().getAvailableQuantity()).isZero();
        assertThat(zeroCaptor.getValue().getInStock()).isFalse();
    }

    @Test
    @DisplayName("CheckStock: отсутствующий товар -> NOT_FOUND, сбой БД -> INTERNAL")
    @SuppressWarnings("unchecked")
    void checkStockShouldReturnNotFoundOrInternalOnErrors() {
        when(inventoryService.getStock("SKU-MISS"))
                .thenThrow(new NoSuchElementException("Stock item not found"));
        when(inventoryService.getStock("SKU-ERR"))
                .thenThrow(new RuntimeException("DB timeout"));

        StreamObserver<CheckStockResponse> notFoundObserver = mock(StreamObserver.class);
        inventoryGrpcService.checkStock(
                CheckStockRequest.newBuilder().setStockId("SKU-MISS").build(),
                notFoundObserver
        );

        ArgumentCaptor<Throwable> notFoundCaptor = ArgumentCaptor.forClass(Throwable.class);
        verify(notFoundObserver).onError(notFoundCaptor.capture());
        assertThat(((StatusRuntimeException) notFoundCaptor.getValue()).getStatus().getCode())
                .isEqualTo(Status.NOT_FOUND.getCode());

        StreamObserver<CheckStockResponse> errorObserver = mock(StreamObserver.class);
        inventoryGrpcService.checkStock(
                CheckStockRequest.newBuilder().setStockId("SKU-ERR").build(),
                errorObserver
        );

        ArgumentCaptor<Throwable> errorCaptor = ArgumentCaptor.forClass(Throwable.class);
        verify(errorObserver).onError(errorCaptor.capture());
        assertThat(((StatusRuntimeException) errorCaptor.getValue()).getStatus().getCode())
                .isEqualTo(Status.INTERNAL.getCode());
    }


}
