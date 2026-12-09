package com.ecommerce.inventoryservice.service;

import com.ecommerce.common.grpc.inventory.StockItem;
import com.ecommerce.inventoryservice.domain.ReservationStatus;
import com.ecommerce.inventoryservice.domain.StockReservation;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "grpc.server.port=0")
@Testcontainers
class InventoryServiceIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private InventoryService inventoryService;

    @Autowired
    private InventoryRepository inventoryRepository;

    @Autowired
    private StockReservationRepository stockReservationRepository;

    @BeforeEach
    void setUp() {
        stockReservationRepository.deleteAll();
        inventoryRepository.deleteAll();
    }

    @Test
    @DisplayName("Concurrency: 40 потоков replenish (+1) + 40 потоков reserve (1) без Lost Updates -> 1040 / 40 / 1000")
    void concurrentMixedReplenishAndReserveShouldPreventLostUpdates() throws InterruptedException {
        String stockId = "SKU-MIXED";
        inventoryService.replenishStock(new ReplenishStockRequest(stockId, 1000));

        int pairsCount = 40;
        int totalThreads = pairsCount * 2;

        ExecutorService executor = Executors.newFixedThreadPool(totalThreads);
        CountDownLatch readyLatch = new CountDownLatch(totalThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch finishLatch = new CountDownLatch(totalThreads);

        AtomicInteger replenished = new AtomicInteger(0);
        AtomicInteger reserved = new AtomicInteger(0);
        AtomicInteger errors = new AtomicInteger(0);

        for (int i = 0; i < totalThreads; i++) {
            final boolean isReplenish = (i % 2 == 0);
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    if (isReplenish) {
                        inventoryService.replenishStock(new ReplenishStockRequest(stockId, 1));
                        replenished.incrementAndGet();
                    } else {
                        StockItem item = StockItem.newBuilder()
                                .setStockId(stockId)
                                .setQuantity(1)
                                .build();
                        if (inventoryService.reserveStock(UUID.randomUUID().toString(), List.of(item))) {
                            reserved.incrementAndGet();
                        }
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (Exception ex) {
                    errors.incrementAndGet();
                } finally {
                    finishLatch.countDown();
                }
            });
        }

        // Ждем готовности всех 80 потоков и запускаем их одновременно на одну строку товара
        assertThat(readyLatch.await(10, TimeUnit.SECONDS)).isTrue();
        startLatch.countDown();
        assertThat(finishLatch.await(10, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        assertThat(errors.get()).isZero();
        assertThat(replenished.get()).isEqualTo(pairsCount);
        assertThat(reserved.get()).isEqualTo(pairsCount);

        InventoryResponse finalStock = inventoryService.getStock(stockId);
        assertThat(finalStock.quantity()).isEqualTo(1040);
        assertThat(finalStock.reservedQuantity()).isEqualTo(40);
        assertThat(finalStock.availableQuantity()).isEqualTo(1000);
        assertThat(stockReservationRepository.count()).isEqualTo(40);
    }

    @Test
    @DisplayName("Concurrency: 10 параллельных потоков резервиурет по 2 шт. из 10 - ровно 5 успещных благодаря SELECT FOR UPDATE")
    void concurrentReserveStockShouldPreventOversellingWithPessimisticLock() throws InterruptedException {
        String stockId = "SKU-CONCURRENT-1";
        inventoryService.replenishStock(new ReplenishStockRequest(stockId, 10));

        int threadCount = 10;
        int quantityPerOrder = 2;

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failCount = new AtomicInteger(0);

        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    StockItem item = StockItem.newBuilder()
                            .setStockId(stockId)
                            .setQuantity(quantityPerOrder)
                            .build();

                    boolean reserved = inventoryService.reserveStock(UUID.randomUUID().toString(), List.of(item));
                    if (reserved) {
                        successCount.incrementAndGet();
                    } else {
                        failCount.incrementAndGet();
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        // Ждем готовности 10 потоков и даем одновременный старт
        assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
        startLatch.countDown();
        assertThat(doneLatch.await(15, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        // Ровно 5 заказов должны зарезервировать по 2 шт. (5 * 2 = 10), а 5 - получить отказ
        assertThat(successCount.get()).isEqualTo(5);
        assertThat(failCount.get()).isEqualTo(5);

        InventoryResponse finalStock = inventoryService.getStock(stockId);
        assertThat(finalStock.quantity()).isEqualTo(10);
        assertThat(finalStock.reservedQuantity()).isEqualTo(10);
        assertThat(finalStock.availableQuantity()).isZero();
    }

    @Test
    @DisplayName("SAGA: снятие резерва и возврат доступного остатка. Перевод брони в статус RELEASED")
    void releaseStockShouldRestoreAvailableQuantityAndUpdateReservationStatus() {
        String stockId = "SKU-SAGA-1";
        String orderId = UUID.randomUUID().toString();
        inventoryService.replenishStock(new ReplenishStockRequest(stockId, 5));

        StockItem item = StockItem.newBuilder()
                .setStockId(stockId)
                .setQuantity(3)
                .build();

        boolean reserved = inventoryService.reserveStock(orderId, List.of(item));
        assertThat(reserved).isTrue();

        InventoryResponse afterResponse = inventoryService.getStock(stockId);
        assertThat(afterResponse.reservedQuantity()).isEqualTo(3);
        assertThat(afterResponse.availableQuantity()).isEqualTo(2);

        // Компенсирующая транзакция SAGA
        inventoryService.releaseStock(orderId);
        InventoryResponse afterRelease = inventoryService.getStock(stockId);
        assertThat(afterRelease.reservedQuantity()).isZero();
        assertThat(afterRelease.availableQuantity()).isEqualTo(5);

        List<StockReservation> releasedReservation = stockReservationRepository
                .findAllByOrderIdAndStatus(orderId, ReservationStatus.RELEASED);
        assertThat(releasedReservation).hasSize(1);
    }

    @Test
    @DisplayName("Concurrency: 10 параллельных поколений по 5 шт. дают ровно 50 шт. без Lost Updates")
    void testConcurrentReplenishStockShouldPreventLostUpdatesWithPessimisticLock() throws InterruptedException {
        String stockId = "SKU-CONCURRENT";
        inventoryService.replenishStock(new ReplenishStockRequest(stockId, 10));

        int threadCount = 10;
        int replenishQuantity = 5;

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);
        AtomicInteger errorCount = new AtomicInteger();

        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    inventoryService.replenishStock(new ReplenishStockRequest(stockId, replenishQuantity));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (Exception ex) {
                    errorCount.incrementAndGet();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
        startLatch.countDown();
        assertThat(doneLatch.await(15, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        assertThat(errorCount.get()).isZero();

        InventoryResponse finalStock = inventoryService.getStock(stockId);
        assertThat(finalStock.quantity()).isEqualTo(60);
        assertThat(finalStock.availableQuantity()).isEqualTo(60);
        assertThat(finalStock.reservedQuantity()).isZero();
    }

    @Test
    @DisplayName("Concurrency: встречное резервирование [A, B] и [B, A] проходит без Deadlock благодаря сортировке")
    void concurrentReserveInOppositeOrderShouldNotDeadlock() throws InterruptedException {
        inventoryService.replenishStock(new ReplenishStockRequest("SKU-A", 100));
        inventoryService.replenishStock(new ReplenishStockRequest("SKU-B", 100));
        int threadCount = 10;

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);
        AtomicInteger successCount = new AtomicInteger(0);

        for (int i = 0; i < threadCount; i++) {
            final boolean reverseOrder = (i % 2 == 1);
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    StockItem itemA = StockItem.newBuilder().setStockId("SKU-A").setQuantity(2).build();
                    StockItem itemB = StockItem.newBuilder().setStockId("SKU-B").setQuantity(3).build();
                    List<StockItem> items = reverseOrder ? List.of(itemB, itemA) : List.of(itemA, itemB);
                    if (inventoryService.reserveStock(UUID.randomUUID().toString(), items)) {
                        successCount.incrementAndGet();
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
        startLatch.countDown();
        assertThat(doneLatch.await(15, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        assertThat(successCount.get()).isEqualTo(10);
        assertThat(inventoryService.getStock("SKU-A").reservedQuantity()).isEqualTo(20);
        assertThat(inventoryService.getStock("SKU-B").reservedQuantity()).isEqualTo(30);
    }

    @Test
    @DisplayName("SAGA CommitStock: списание физического остатка, перевод в COMMITTED и идемпотентный повтор")
    void commitStockShouldDeductPhysicalStockAndBeIdempotentInPostgres() {
        String stockId = "SKU-COMMIT-IT";
        String orderId = UUID.randomUUID().toString();
        inventoryService.replenishStock(new ReplenishStockRequest(stockId, 10));

        StockItem item = StockItem.newBuilder()
                .setStockId(stockId)
                .setQuantity(3)
                .build();

        assertThat(inventoryService.reserveStock(orderId, List.of(item))).isTrue();

        // Финальное списание при COMPLETED
        inventoryService.commitStock(orderId);

        InventoryResponse afterCommit = inventoryService.getStock(stockId);
        assertThat(afterCommit.quantity()).isEqualTo(7);
        assertThat(afterCommit.reservedQuantity()).isZero();
        assertThat(afterCommit.availableQuantity()).isEqualTo(7);

        List<StockReservation> committedReservations = stockReservationRepository
                .findAllByOrderIdAndStatus(orderId, ReservationStatus.COMMITTED);

        assertThat(committedReservations).hasSize(1);

        // Проверка идемпотентности при ретрае
        inventoryService.commitStock(orderId);

        InventoryResponse afterRetry = inventoryService.getStock(stockId);
        assertThat(afterRetry.quantity()).isEqualTo(7);
        assertThat(afterRetry.reservedQuantity()).isZero();
    }
}
