package com.ecommerce.inventoryservice.service;

import com.ecommerce.common.grpc.inventory.StockItem;
import com.ecommerce.inventoryservice.domain.InventoryItem;
import com.ecommerce.inventoryservice.domain.ReservationStatus;
import com.ecommerce.inventoryservice.domain.StockReservation;
import com.ecommerce.inventoryservice.dto.InventoryResponse;
import com.ecommerce.inventoryservice.dto.ReplenishStockRequest;
import com.ecommerce.inventoryservice.repository.InventoryRepository;
import com.ecommerce.inventoryservice.repository.StockReservationRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InventoryServiceTest {

    @Mock
    private InventoryRepository inventoryRepository;

    @Mock
    private StockReservationRepository stockReservationRepository;

    @InjectMocks
    private InventoryService inventoryService;


    @Test
    @DisplayName("Пополнение склада: создание нового товара если его еще нет")
    void testReplenishStockReturnsInventoryResponse() {
        ReplenishStockRequest request = new ReplenishStockRequest("SKU-100", 50);

        when(inventoryRepository.findByStockIdWithLock("SKU-100")).thenReturn(Optional.empty());
        when(inventoryRepository.save(any(InventoryItem.class))).thenAnswer(invocation -> {
            InventoryItem item = invocation.getArgument(0);
            item.setId(UUID.randomUUID());
            return item;
        });

        InventoryResponse response = inventoryService.replenishStock(request);

        assertThat(response.stockId()).isEqualTo("SKU-100");
        assertThat(response.quantity()).isEqualTo(50);
        assertThat(response.availableQuantity()).isEqualTo(50);
        verify(inventoryRepository).save(any(InventoryItem.class));
    }

    @Test
    @DisplayName("Пополнение склада: увеличение остатка уже существующего товара")
    void testReplenishStockReturnsInventoryResponseWithMoreDetails() {
        ReplenishStockRequest request = new ReplenishStockRequest("SKU-100", 50);
        InventoryItem existingItem = InventoryItem.builder()
                .id(UUID.randomUUID())
                .stockId("SKU-100")
                .quantity(50)
                .reservedQuantity(10)
                .build();

        when(inventoryRepository.findByStockIdWithLock("SKU-100")).thenReturn(Optional.of(existingItem));
        when(inventoryRepository.save(any(InventoryItem.class))).thenReturn(existingItem);

        InventoryResponse response = inventoryService.replenishStock(request);

        assertThat(response.quantity()).isEqualTo(100);
        assertThat(response.reservedQuantity()).isEqualTo(10);
        assertThat(response.availableQuantity()).isEqualTo(90);
        verify(inventoryRepository).save(any(InventoryItem.class));
    }

    @Test
    @DisplayName("Получение остатков товара: если такой товар существует")
    void testGetStockReturnsInventoryResponseIfExists() {
        InventoryItem item = InventoryItem.builder()
                .id(UUID.randomUUID())
                .stockId("SKU-100")
                .quantity(50)
                .reservedQuantity(10)
                .build();

        when(inventoryRepository.findByStockId("SKU-100")).thenReturn(Optional.of(item));

        InventoryResponse response = inventoryService.getStock("SKU-100");

        assertThat(response.stockId()).isEqualTo("SKU-100");
        assertThat(response.availableQuantity()).isEqualTo(40);
    }

    @Test
    @DisplayName("Получение остатков товара: NoSuchElementException если такого нет")
    void testGetStockReturnsNoSuchElementExceptionIfNotExists() {
        when(inventoryRepository.findByStockId("SKU-100")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> inventoryService.getStock("SKU-100"))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("Stock item not found for stockId=SKU-100");
    }

    @Test
    @DisplayName("Резервирование (gRPC): успешная бронь при наличии достаточного количества")
    void testReserveStockSuccessIfEnoughStockAndExists() {
        String orderId = "order-123";
        StockItem stockItem = StockItem.newBuilder()
                .setStockId("SKU-100")
                .setQuantity(5)
                .build();

        InventoryItem inventoryItem = InventoryItem.builder()
                .id(UUID.randomUUID())
                .stockId("SKU-100")
                .quantity(10)
                .reservedQuantity(3) // Доступно получается 7 штук
                .build();

        when(inventoryRepository.findByStockIdWithLock("SKU-100")).thenReturn(Optional.of(inventoryItem));
        when(inventoryRepository.save(any(InventoryItem.class))).thenReturn(inventoryItem);

        boolean reserved = inventoryService.reserveStock(orderId, List.of(stockItem));

        assertThat(reserved).isTrue();
        assertThat(inventoryItem.getReservedQuantity()).isEqualTo(8); // 3 + 5

        ArgumentCaptor<StockReservation> captor = ArgumentCaptor.forClass(StockReservation.class);

        InOrder inOrder = inOrder(stockReservationRepository, inventoryRepository);
        inOrder.verify(stockReservationRepository).lockByOrderId(orderId);
        inOrder.verify(inventoryRepository).findByStockIdWithLock("SKU-100");
        inOrder.verify(inventoryRepository).save(any(InventoryItem.class));
        inOrder.verify(stockReservationRepository).save(captor.capture());

        StockReservation reservation = captor.getValue();
        assertThat(reservation.getOrderId()).isEqualTo(orderId);
        assertThat(reservation.getStockId()).isEqualTo("SKU-100");
        assertThat(reservation.getQuantity()).isEqualTo(5);
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.RESERVED);
    }

    @Test
    @DisplayName("Резервирование (gRPC): отказ если кол-во больше или нет такого товара")
    void testReserveStockFailedIfNotEnoughStockAndNotExists() {
        String orderId = "order-123";
        StockItem stockItem = StockItem.newBuilder()
                .setStockId("SKU-100")
                .setQuantity(10)
                .build();

        InventoryItem inventoryItem = InventoryItem.builder()
                .id(UUID.randomUUID())
                .stockId("SKU-100")
                .quantity(10)
                .reservedQuantity(3) // Доступно получается 7 штук
                .build();

        when(inventoryRepository.findByStockIdWithLock("SKU-100")).thenReturn(Optional.of(inventoryItem));

        boolean reserved = inventoryService.reserveStock(orderId, List.of(stockItem));

        assertThat(reserved).isFalse();
        assertThat(inventoryItem.getReservedQuantity()).isEqualTo(3); // не изменилось


        verify(stockReservationRepository, never()).save(any(StockReservation.class));
    }

    @Test
    @DisplayName("CommitStock: списание физического остатка, сортировка блокировок и статус COMMITTED")
    void testCommitStockShouldDeductPhysicalAndReservedStockInSortedOrder() {
        String orderId = "order-commit-1";

        StockReservation resB = StockReservation.builder()
                .id(UUID.randomUUID())
                .orderId(orderId)
                .stockId("SKU-B")
                .quantity(2)
                .status(ReservationStatus.RESERVED)
                .build();

        StockReservation resA = StockReservation.builder()
                .id(UUID.randomUUID())
                .orderId(orderId)
                .stockId("SKU-A")
                .quantity(3)
                .status(ReservationStatus.RESERVED)
                .build();

        InventoryItem itemA = InventoryItem.builder()
                .id(UUID.randomUUID())
                .stockId("SKU-A")
                .quantity(10)
                .reservedQuantity(3)
                .build();

        InventoryItem itemB = InventoryItem.builder()
                .id(UUID.randomUUID())
                .stockId("SKU-B")
                .quantity(5)
                .reservedQuantity(2)
                .build();

        // Возвращаем в обратном порядке для проверки сортировки перед FOR UPDATE
        when(stockReservationRepository.findAllByOrderIdAndStatus(orderId, ReservationStatus.RESERVED))
                .thenReturn(List.of(resB, resA));
        when(inventoryRepository.findByStockIdWithLock("SKU-A")).thenReturn(Optional.of(itemA));
        when(inventoryRepository.findByStockIdWithLock("SKU-B")).thenReturn(Optional.of(itemB));

        inventoryService.commitStock(orderId);

        // Проверяем списание физического остатка(quantity) и резерва(reservedQuantity)
        assertThat(itemA.getQuantity()).isEqualTo(7);
        assertThat(itemA.getReservedQuantity()).isZero();
        assertThat(itemB.getQuantity()).isEqualTo(3);
        assertThat(itemB.getReservedQuantity()).isZero();
        assertThat(resA.getStatus()).isEqualTo(ReservationStatus.COMMITTED);
        assertThat(resB.getStatus()).isEqualTo(ReservationStatus.COMMITTED);

        // Фиксируем строгую иерархию блокировок: advisor lock -> SKU-A -> SKU-B
        InOrder inOrder = inOrder(stockReservationRepository, inventoryRepository);
        inOrder.verify(stockReservationRepository).lockByOrderId(orderId);
        inOrder.verify(inventoryRepository).findByStockIdWithLock("SKU-A");
        inOrder.verify(inventoryRepository).findByStockIdWithLock("SKU-B");
    }

    @Test
    @DisplayName("CommitStock: повторный вызов для уже COMMITTED заказа проходит идемпотентно")
    void testCommitStockShouldBeIdempotentWhenAlreadyCommitted() {
        String orderId = "order-already-committed";

        when(stockReservationRepository.findAllByOrderIdAndStatus(orderId, ReservationStatus.RESERVED))
                .thenReturn(List.of());
        when(stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.COMMITTED))
                .thenReturn(true);

        inventoryService.commitStock(orderId);

        verifyNoMoreInteractions(inventoryRepository);
        verify(stockReservationRepository, never()).save(any(StockReservation.class));
    }

    @Test
    @DisplayName("CommitStock: отсутствие активной и подтверждённой брони -> IllegalStateException")
    void testCommitStockShouldThrowWhenNoActiveReservationFound() {
        String orderId = "order-no-reservation";

        when(stockReservationRepository.findAllByOrderIdAndStatus(orderId, ReservationStatus.RESERVED))
                .thenReturn(List.of());
        when(stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.COMMITTED))
                .thenReturn(false);

        assertThatThrownBy(() -> inventoryService.commitStock(orderId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(orderId);

        verifyNoInteractions(inventoryRepository);
    }

    @Test
    @DisplayName("InventoryItem.commitReservation: валидация неположительного количества и нехватки резерва")
    void testCommitReservationValidation() {
        InventoryItem item = InventoryItem.builder()
                .stockId("SKU-VALID")
                .quantity(5)
                .reservedQuantity(2)
                .build();

        assertThatThrownBy(() -> item.commitReservation(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> item.commitReservation(3))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SKU-VALID");
    }

    @Test
    @DisplayName("SAGA: успешное снятие брони товара при отмене заказа")
    void testReleaseStockSuccessful() {
        String orderId = "order-123";
        StockReservation reservation = StockReservation.builder()
                .id(UUID.randomUUID())
                .orderId(orderId)
                .stockId("SKU-100")
                .quantity(5)
                .status(ReservationStatus.RESERVED)
                .build();

        InventoryItem item = InventoryItem.builder()
                .id(UUID.randomUUID())
                .stockId("SKU-100")
                .quantity(10)
                .reservedQuantity(7)
                .build();

        when(stockReservationRepository.findAllByOrderIdAndStatus(orderId, ReservationStatus.RESERVED))
                .thenReturn(List.of(reservation));
        when(inventoryRepository.findByStockIdWithLock("SKU-100"))
                .thenReturn(Optional.of(item));

        inventoryService.releaseStock(orderId);

        assertThat(item.getReservedQuantity()).isEqualTo(2);
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.RELEASED);

        InOrder inOrder = inOrder(stockReservationRepository, inventoryRepository);
        inOrder.verify(stockReservationRepository).lockByOrderId(orderId);
        inOrder.verify(stockReservationRepository).findAllByOrderIdAndStatus(orderId, ReservationStatus.RESERVED);
        inOrder.verify(inventoryRepository).findByStockIdWithLock("SKU-100");
        inOrder.verify(inventoryRepository).save(any(InventoryItem.class));
        inOrder.verify(stockReservationRepository).save(any(StockReservation.class));
    }

    @Test
    @DisplayName("Резерверование (gRPC): возврат false при пустом списке товаров")
    void testReserveStockReturnsFalseWhenItemsEmpty() {
        boolean reserved = inventoryService.reserveStock("order-empty", List.of());

        assertThat(reserved).isFalse();
        verifyNoInteractions(inventoryRepository, stockReservationRepository);
    }

    @Test
    @DisplayName("Резервирование (gRPC): сортировка блокировок по stockId и агрегация дублей")
    void testReserveStockLocksInSortedOrderAndAggregateDuplicates() {
        String orderId = "order-multi";

        List<StockItem> items = List.of(
                StockItem.newBuilder().setStockId("SKU-B").setQuantity(2).build(),
                StockItem.newBuilder().setStockId("SKU-A").setQuantity(1).build(),
                StockItem.newBuilder().setStockId("SKU-B").setQuantity(3).build()
        );

        InventoryItem itemA = InventoryItem.builder()
                .id(UUID.randomUUID())
                .stockId("SKU-A")
                .quantity(10)
                .reservedQuantity(0)
                .build();

        InventoryItem itemB = InventoryItem.builder()
                .id(UUID.randomUUID())
                .stockId("SKU-B")
                .quantity(10)
                .reservedQuantity(0)
                .build();

        when(inventoryRepository.findByStockIdWithLock("SKU-A")).thenReturn(Optional.of(itemA));
        when(inventoryRepository.findByStockIdWithLock("SKU-B")).thenReturn(Optional.of(itemB));

        boolean reserved = inventoryService.reserveStock(orderId, items);

        assertThat(reserved).isTrue();
        assertThat(itemA.getReservedQuantity()).isEqualTo(1);
        assertThat(itemB.getReservedQuantity()).isEqualTo(5);

        InOrder inOrder = inOrder(inventoryRepository);
        inOrder.verify(inventoryRepository).findByStockIdWithLock("SKU-A");
        inOrder.verify(inventoryRepository).findByStockIdWithLock("SKU-B");
    }

    @Test
    @DisplayName("SAGA Tombstone: releaseStock на пустой броне ставит RELEASED маркер и блокирует запаздалый reserveStock")
    void testReleaseStockCreatesTombstoneAndBlocksLateReserveStock() {
        String orderId = "order-timeout-race";
        StockItem item = StockItem.newBuilder()
                .setStockId("SKU-100")
                .setQuantity(2)
                .build();

        when(stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.COMMITTED))
                .thenReturn(false);
        when(stockReservationRepository.findAllByOrderIdAndStatus(orderId, ReservationStatus.RESERVED))
                .thenReturn(List.of());
        when(stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.RELEASED))
                .thenReturn(false) // при releasedStock маркера еще нет
                .thenReturn(true); // при запоздалом reserveStock маркер уже есть

        inventoryService.releaseStock(orderId);

        ArgumentCaptor<StockReservation> tombstoneCaptor = ArgumentCaptor.forClass(StockReservation.class);
        verify(stockReservationRepository).save(tombstoneCaptor.capture());
        assertThat(tombstoneCaptor.getValue().getOrderId()).isEqualTo(orderId);
        assertThat(tombstoneCaptor.getValue().getStockId()).isEqualTo("__TOMBSTONE__");
        assertThat(tombstoneCaptor.getValue().getStatus()).isEqualTo(ReservationStatus.RELEASED);

        boolean reserved = inventoryService.reserveStock(orderId, List.of(item));
        assertThat(reserved).isFalse();
        verify(inventoryRepository, never()).findByStockIdWithLock(any());
    }

    @Test
    @DisplayName("Резервирование (gRPC): возврат false при items == null без NPE")
    void testReserveStockReturnsFalseWhenItemsNull() {
        boolean reserved = inventoryService.reserveStock("order-null-items", null);

        assertThat(reserved).isFalse();
        verifyNoInteractions(inventoryRepository, stockReservationRepository);
    }

    @Test
    @DisplayName("Резервирование (gRPC): пустой stockId или quantity <= 0 выбрасывает IllegalArgumentException")
    void testReserveStockThrowsWhenInvalidStockIdOrNonPositiveQuantity() {
        StockItem zeroQtyItem = StockItem.newBuilder()
                .setStockId("SKU-100")
                .setQuantity(0)
                .build();
        StockItem negativeQtyItem = StockItem.newBuilder()
                .setStockId("SKU-100")
                .setQuantity(-2)
                .build();
        StockItem blankStockIdItem = StockItem.newBuilder()
                .setStockId("   ")
                .setQuantity(1)
                .build();

        assertThatThrownBy(() -> inventoryService.reserveStock("order-1", List.of(zeroQtyItem)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inventoryService.reserveStock("order-2", List.of(negativeQtyItem)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inventoryService.reserveStock("order-3", List.of(blankStockIdItem)))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(inventoryRepository, stockReservationRepository);
    }

    @Test
    @DisplayName("Резервирование (gRPC): повторный/запоздалый вызов для уже COMMITTED заказа возвращает false")
    void testReserveStockReturnsFalseWhenAlreadyCommitted() {
        String orderId = "order-committed";
        StockItem item = StockItem.newBuilder()
                .setStockId("SKU-100")
                .setQuantity(2)
                .build();

        when(stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.COMMITTED))
                .thenReturn(true);

        boolean reserved = inventoryService.reserveStock(orderId, List.of(item));

        assertThat(reserved).isFalse();
        verify(stockReservationRepository).lockByOrderId(orderId);
        verify(inventoryRepository, never()).findByStockIdWithLock(any());
        verify(stockReservationRepository, never()).save(any(StockReservation.class));
    }

    @Test
    @DisplayName("SAGA: releaseStock для уже COMMITTED заказа не создаёт RELEASED tombstone")
    void testReleaseStockDoesNotCreateTombstoneWhenAlreadyCommitted() {
        String orderId = "order-committed-release";

        when(stockReservationRepository.findAllByOrderIdAndStatus(orderId, ReservationStatus.RESERVED))
                .thenReturn(List.of());
        when(stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.COMMITTED))
                .thenReturn(true);

        inventoryService.releaseStock(orderId);

        verify(stockReservationRepository).lockByOrderId(orderId);
        verify(stockReservationRepository, never()).save(any(StockReservation.class));
        verifyNoInteractions(inventoryRepository);
    }

    @Test
    @DisplayName("InventoryItem.reserve и release: валидация неположительного количества")
    void testInventoryItemReserveAndReleaseValidation() {
        InventoryItem item = InventoryItem.builder()
                .stockId("SKU-VALID")
                .quantity(10)
                .reservedQuantity(3)
                .build();

        assertThatThrownBy(() -> item.reserve(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> item.reserve(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> item.release(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> item.release(-5))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(item.getReservedQuantity()).isEqualTo(3);
    }

}
