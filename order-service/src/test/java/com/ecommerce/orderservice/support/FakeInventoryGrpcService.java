package com.ecommerce.orderservice.support;

import com.ecommerce.common.grpc.inventory.CheckStockRequest;
import com.ecommerce.common.grpc.inventory.CheckStockResponse;
import com.ecommerce.common.grpc.inventory.CommitStockRequest;
import com.ecommerce.common.grpc.inventory.CommitStockResponse;
import com.ecommerce.common.grpc.inventory.InventoryServiceGrpc;
import com.ecommerce.common.grpc.inventory.ReleaseStockRequest;
import com.ecommerce.common.grpc.inventory.ReleaseStockResponse;
import com.ecommerce.common.grpc.inventory.ReserveStockRequest;
import com.ecommerce.common.grpc.inventory.ReserveStockResponse;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class FakeInventoryGrpcService extends InventoryServiceGrpc.InventoryServiceImplBase {

    private final List<String> reservedOrderIds = new CopyOnWriteArrayList<>();
    private final List<String> releasedOrderIds = new CopyOnWriteArrayList<>();
    private final List<String> committedOrderIds = new CopyOnWriteArrayList<>();
    private volatile boolean inStock = true;
    private volatile boolean reserveResult = true;
    private volatile boolean releaseResult = true;
    private volatile boolean commitResult = true;
    private volatile Status checkStockError;
    private volatile Status reserveError;
    private volatile Status releaseError;
    private volatile Status commitError;

    public void reset() {
        inStock = true;
        reserveResult = true;
        releaseResult = true;
        commitResult = true;
        checkStockError = null;
        reserveError = null;
        releaseError = null;
        commitError = null;
        reservedOrderIds.clear();
        releasedOrderIds.clear();
        committedOrderIds.clear();
    }

    public void setInStock(boolean inStock) {
        this.inStock = inStock;
    }

    public void setCheckStockError(Status checkStockError) {
        this.checkStockError = checkStockError;
    }

    public void setReserveResult(boolean reserveResult) {
        this.reserveResult = reserveResult;
    }

    public void setReserveError(Status reserveError) {
        this.reserveError = reserveError;
    }

    public void setReleaseResult(boolean releaseResult) {
        this.releaseResult = releaseResult;
    }

    public void setReleaseError(Status releaseError) {
        this.releaseError = releaseError;
    }

    public void setCommitResult(boolean commitResult) {
        this.commitResult = commitResult;
    }

    public void setCommitError(Status commitError) {
        this.commitError = commitError;
    }

    public List<String> getReservedOrderIds() {
        return List.copyOf(reservedOrderIds);
    }

    public List<String> getReleasedOrderIds() {
        return List.copyOf(releasedOrderIds);
    }

    public List<String> getCommittedOrderIds() {
        return List.copyOf(committedOrderIds);
    }

    @Override
    public void checkStock(CheckStockRequest request, StreamObserver<CheckStockResponse> responseObserver) {
        if (checkStockError != null) {
            responseObserver.onError(checkStockError.withDescription("Simulated checkStock error").asRuntimeException());
            return;
        }
        responseObserver.onNext(CheckStockResponse.newBuilder()
                .setStockId(request.getStockId())
                .setAvailableQuantity(inStock ? 10 : 0)
                .setInStock(inStock)
                .build());
        responseObserver.onCompleted();
    }

    @Override
    public void reserveStock(ReserveStockRequest request, StreamObserver<ReserveStockResponse> responseObserver) {
        if (reserveError != null) {
            responseObserver.onError(reserveError.withDescription("Simulated reserveStock error").asRuntimeException());
            return;
        }
        if (reserveResult) {
            reservedOrderIds.add(request.getOrderId());
        }
        responseObserver.onNext(ReserveStockResponse.newBuilder()
                .setOrderId(request.getOrderId())
                .setSuccess(reserveResult)
                .setMessage(reserveResult ? "Reserved" : "Insufficient stock")
                .build());
        responseObserver.onCompleted();
    }

    @Override
    public void releaseStock(ReleaseStockRequest request, StreamObserver<ReleaseStockResponse> responseObserver) {
        if (releaseError != null) {
            responseObserver.onError(releaseError.withDescription("Simulated releaseStock error").asRuntimeException());
            return;
        }
        if (releaseResult) {
            releasedOrderIds.add(request.getOrderId());
        }
        responseObserver.onNext(ReleaseStockResponse.newBuilder()
                .setOrderId(request.getOrderId())
                .setSuccess(releaseResult)
                .setMessage(releaseResult ? "Released" : "Release failed")
                .build());
        responseObserver.onCompleted();
    }

    @Override
    public void commitStock(CommitStockRequest request, StreamObserver<CommitStockResponse> responseObserver) {
        if (commitError != null) {
            responseObserver.onError(commitError.withDescription("Simulated commitStock error").asRuntimeException());
            return;
        }
        if (commitResult) {
            committedOrderIds.add(request.getOrderId());
        }
        responseObserver.onNext(CommitStockResponse.newBuilder()
                .setOrderId(request.getOrderId())
                .setSuccess(commitResult)
                .setMessage(commitResult ? "Committed" : "No active reservation")
                .build());
        responseObserver.onCompleted();
    }
}
