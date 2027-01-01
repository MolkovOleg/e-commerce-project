package com.ecommerce.inventoryservice.service;

import com.ecommerce.common.grpc.inventory.StockItem;
import com.ecommerce.inventoryservice.domain.InventoryItem;
import com.ecommerce.inventoryservice.domain.ReservationStatus;
import com.ecommerce.inventoryservice.domain.StockReservation;
import com.ecommerce.inventoryservice.dto.InventoryResponse;
import com.ecommerce.inventoryservice.dto.ReplenishStockRequest;
import com.ecommerce.inventoryservice.repository.InventoryRepository;
import com.ecommerce.inventoryservice.repository.StockReservationRepository;
import io.grpc.Context;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class InventoryService {

    private final InventoryRepository inventoryRepository;
    private final StockReservationRepository stockReservationRepository;

    /**
     * Пополнение остатков товара на складе или создание нового (REST API).
     * Использует пессимистическую блокировку SELECT FOR UPDATE для предотвращения Lost Updates
     */
    @Transactional
    public InventoryResponse replenishStock(ReplenishStockRequest request) {
        InventoryItem item = inventoryRepository.findByStockIdWithLock(request.stockId())
                .map(existingItem -> {
                    existingItem.setQuantity(Math.addExact(existingItem.getQuantity(), request.quantity()));
                    return existingItem;
                })
                .orElseGet(() -> InventoryItem.builder()
                        .stockId(request.stockId())
                        .quantity(request.quantity())
                        .reservedQuantity(0)
                        .build());

        InventoryItem savedItem = inventoryRepository.save(item);
        log.info("Success replenish items with stockId={} quantity={} and total quantity={}",
                request.stockId(), request.quantity(), savedItem.getQuantity());
        return mapToResponse(savedItem);
    }

    /**
     * Получение информации об остатке (REST & gRPC CheckStock)
     */
    @Transactional(readOnly = true)
    public InventoryResponse getStock(String stockId) {
        InventoryItem item = inventoryRepository.findByStockId(stockId)
                .orElseThrow(() -> new NoSuchElementException("Stock item not found for stockId=" + stockId));
        return mapToResponse(item);
    }

    /**
     * Атомарное резервирование товаров под заказ (gRPC ReserveStock)
     * 1. Сортируем stockId через TreeMap для полной защиты от DeadLock
     * 2. Агрегирует количества для исключений коллизии повторных позиций
     * 3. В едином проходе блокирует строки и проверяет доступность остатка
     */
    @Transactional
    public boolean reserveStock(String orderId, List<StockItem> items) {
        if (items == null || items.isEmpty()) {
            log.warn("Cannot reserve stock for orderId={}: items list is empty", orderId);
            return false;
        }

        for (StockItem item : items) {
            if (item.getStockId().isBlank() || item.getQuantity() <= 0) {
                throw new IllegalArgumentException(
                        "Invalid stock item for orderId=" + orderId + ": stockId=" + item.getStockId()
                                + ", quantity=" + item.getQuantity());
            }
        }

        log.info("Trying to reserve items with orderId={}, itemsCount={}", orderId, items.size());

        // Формируем блокировку для одного orderId, чтобы компенсация releaseStock при таймауте gRPC
        // не записала tombstone раньше COMMIT
        stockReservationRepository.lockByOrderId(orderId);

        // Проверка, что запоздалый/повторный запрос не зарезервировал уже завершенный заказ повторно
        if (stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.COMMITTED)) {
            log.warn("Cannot reserve stock for orderId={}: reservation already COMMITTED", orderId);
            return false;
        }

        // Защита от гонки во времени (Out-of-Order): если компенсация releaseStock пришла раньше запоздалого запроса
        // на бронь (например, после таймаута клиента), наличие tombstone-маркера RELEASED запрещает резервирование
        if (stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.RELEASED)) {
            log.warn("Cannot reserve stock for orderId={}: reservation already marked as RELEASED (tombstone)", orderId);
            return false;
        }

        // Идемпотентность при повторных сетевых ретраях для уже зарезервированного заказа
        if (stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.RESERVED)) {
            log.warn("Stock already reserved for orderId={}, returning idempotent true", orderId);
            return true;
        }

        Map<String, Integer> requiredQuantities = items.stream()
                .collect(Collectors.groupingBy(
                        StockItem::getStockId,
                        TreeMap::new,
                        Collectors.summingInt(StockItem::getQuantity)
                ));

        Map<String, InventoryItem> lockedItems = new HashMap<>();

        // 1. Блокировка и валидация остатков
        for (Map.Entry<String, Integer> entry : requiredQuantities.entrySet()) {
            String stockId = entry.getKey();
            int requiredQty = entry.getValue();

            InventoryItem item = inventoryRepository.findByStockIdWithLock(stockId).orElse(null);
            if (item == null || !item.isAvailable(requiredQty)) {
                log.warn("Cannot reserve stockId={}: required={}, available={}",
                        stockId, requiredQty, item != null ? item.getAvailableQuantity() : 0);
                return false;
            }
            lockedItems.put(stockId, item);
        }

        // Защита от зависших броней: если клиент (order-service) уже отвалился по 3с дедлайну или разорвал соединение,
        // принудительно прерываем выполнение для отката транзакции на стороне склада
        if (Context.current().isCancelled()) {
            throw new IllegalStateException("gRPC call was cancelled or timed out for orderId=" + orderId);
        }

        // 2. Применение резерва
        for (Map.Entry<String, Integer> entry : requiredQuantities.entrySet()) {
            InventoryItem item = lockedItems.get(entry.getKey());
            item.reserve(entry.getValue());
            inventoryRepository.save(item);
        }

        // 3. Сохранение записей бронирования
        for (StockItem item : items) {
            StockReservation reservation = StockReservation.builder()
                    .orderId(orderId)
                    .stockId(item.getStockId())
                    .quantity(item.getQuantity())
                    .status(ReservationStatus.RESERVED)
                    .build();
            stockReservationRepository.save(reservation);
        }

        log.info("Success reservation of items with orderId={}", orderId);
        return true;
    }

    /**
     * Финальное списание зарезервированного товара при переходе заказа в COMPLETED (gRPC CommitStock).
     * Идемпотентен при повторном вызове, если брони заказа уже переведены в COMMITED.
     */
    @Transactional
    public void commitStock(String orderId) {
        log.info("Committing reserved stock for orderId={}", orderId);

        // Сериализуем операции с бронями этого заказа относительно reserveStock/releaseStock
        stockReservationRepository.lockByOrderId(orderId);

        List<StockReservation> reservations = stockReservationRepository
                .findAllByOrderIdAndStatus(orderId, ReservationStatus.RESERVED)
                .stream()
                .sorted(Comparator.comparing(StockReservation::getStockId))
                .toList();

        if (reservations.isEmpty()) {
            if (stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.COMMITTED)) {
                log.warn("Stock already committed for orderId={}, returning idempotently", orderId);
                return;
            }
            throw new IllegalStateException("No active RESERVED stock found to commit for orderId=" + orderId);
        }

        for (StockReservation reservation : reservations) {
            InventoryItem item = inventoryRepository.findByStockIdWithLock(reservation.getStockId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Inventory item not found for stockId=" + reservation.getStockId()
                    ));

            item.commitReservation(reservation.getQuantity());
            inventoryRepository.save(item);

            reservation.setStatus(ReservationStatus.COMMITTED);
            stockReservationRepository.save(reservation);
        }

        log.info("Successfully committed {} stock reservations for orderId={}", reservations.size(), orderId);
    }

    /**
     * Компенсирующее действие SAGA: снятие резерва при сбое заказа (gRPC ReleaseStock)
     */
    @Transactional
    public void releaseStock(String orderId) {
        log.info("Release items if some problems with orderId={}", orderId);

        // Гарантируем, что параллельный reserveStock по этому же orderId либо уже закоммитился, либо откатился
        stockReservationRepository.lockByOrderId(orderId);

        // Поиск с сортировкой по stockId для согласования порядка и взятия блокировок
        List<StockReservation> reservations = stockReservationRepository
                .findAllByOrderIdAndStatus(orderId, ReservationStatus.RESERVED)
                .stream()
                .sorted(Comparator.comparing(StockReservation::getStockId))
                .toList();

        // Если активных броней нет (например, отмена прибежала раньше запоздалого reserveStock из-за таймаута),
        // оставляем tombstone-маркер RELEASED. Используем quantity=1 из-за ограничения БД (CHECK quantity > 0)
        if (reservations.isEmpty()) {
            if (stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.COMMITTED)) {
                log.warn("Cannot release stock for orderId={}: reservation already COMMITTED", orderId);
                return;
            }

            if (!stockReservationRepository.existsByOrderIdAndStatus(orderId, ReservationStatus.RELEASED)) {
                StockReservation tombstone = StockReservation.builder()
                        .orderId(orderId)
                        .stockId("__TOMBSTONE__")
                        .quantity(1)
                        .status(ReservationStatus.RELEASED)
                        .build();
                stockReservationRepository.save(tombstone);
                log.info("Saved RELEASED tombstone for orderId={}", orderId);
            }
            return;
        }

        for (StockReservation reservation : reservations) {
            inventoryRepository.findByStockIdWithLock(reservation.getStockId())
                    .ifPresent(item -> {
                        item.release(reservation.getQuantity());
                        inventoryRepository.save(item);
                    });
            reservation.setStatus(ReservationStatus.RELEASED);
            stockReservationRepository.save(reservation);
        }

        log.info("Success releasing {} items with orderId={}", reservations.size(), orderId);
    }

    private InventoryResponse mapToResponse(InventoryItem item) {
        return new InventoryResponse(
                item.getId(),
                item.getStockId(),
                item.getQuantity(),
                item.getReservedQuantity(),
                item.getAvailableQuantity()
        );
    }
}
