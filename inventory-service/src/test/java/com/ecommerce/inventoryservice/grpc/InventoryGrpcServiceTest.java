package com.ecommerce.inventoryservice.grpc;

import com.ecommerce.common.grpc.inventory.CommitStockRequest;
import com.ecommerce.common.grpc.inventory.CommitStockResponse;
import com.ecommerce.common.grpc.inventory.ReleaseStockRequest;
import com.ecommerce.common.grpc.inventory.ReleaseStockResponse;
import com.ecommerce.common.grpc.inventory.ReserveStockRequest;
import com.ecommerce.common.grpc.inventory.ReserveStockResponse;
import com.ecommerce.common.grpc.inventory.StockItem;
import com.ecommerce.inventoryservice.service.InventoryService;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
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

}
