package com.ecommerce.orderservice.service;

import com.ecommerce.common.exception.ServiceUnavailableException;
import com.ecommerce.orderservice.client.ProductClient;
import com.ecommerce.orderservice.client.ProductDetailsResponse;
import com.ecommerce.orderservice.domain.Order;
import com.ecommerce.orderservice.domain.OrderItem;
import com.ecommerce.orderservice.domain.OrderStatus;
import com.ecommerce.orderservice.domain.OutboxMessage;
import com.ecommerce.orderservice.domain.OutboxStatus;
import com.ecommerce.orderservice.dto.CreateOrderRequest;
import com.ecommerce.orderservice.dto.OrderItemResponse;
import com.ecommerce.orderservice.dto.OrderResponse;
import com.ecommerce.orderservice.dto.outbox.OrderCreatedPayload;
import com.ecommerce.orderservice.dto.outbox.OrderStatusChangedPayload;
import com.ecommerce.orderservice.grpc.InventoryGrpcClient;
import com.ecommerce.orderservice.repository.OrderRepository;
import com.ecommerce.orderservice.repository.OutboxMessageRepository;
import com.ecommerce.orderservice.scheduler.OutboxTraceHelper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Service
@RequiredArgsConstructor
public class OrderService {

    public static final String ORDER_CREATED_TOPIC = "order.created";
    public static final String ORDER_STATUS_CHANGED_TOPIC = "order.status-changed";
    public static final String RELEASE_STOCK_TOPIC = "inventory.release-stock";
    public static final String AGGREGATE_TYPE_ORDER = "ORDER";
    public static final BigDecimal MAX_ORDER_AMOUNT = new BigDecimal("9999999999.99");

    private final OutboxCompensationService outboxCompensationService;
    private final OrderRepository orderRepository;
    private final OutboxMessageRepository outboxMessageRepository;
    private final OutboxTraceHelper outboxTraceHelper;
    private final InventoryGrpcClient inventoryGrpcClient;
    private final ProductClient productClient;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public OrderResponse createOrder(UUID userId, CreateOrderRequest request) {
        return this.createOrder(userId, "", request);
    }

    /**
     * Создание заказа: SAGA + Transactional Outbox
     * Сохраняет userEmail на самом заказе для последующих уведомлений о смене статуса
     */
    public OrderResponse createOrder(UUID userId, String userEmail, CreateOrderRequest request) {
        log.info("Starting order creation for userId={}, itemsCount={}", userId, request.items().size());

        // 1. Создание сущности заказа и его товаров (расчет цен вне транзакции БД)
        UUID orderId = UUID.randomUUID();
        Order order = Order.builder()
                .id(orderId)
                .userId(userId)
                .userEmail(userEmail != null ? userEmail : "")
                .status(OrderStatus.NEW)
                .build();

        BigDecimal totalAmount = BigDecimal.ZERO;

        for (var itemReq : request.items()) {

            // Валидация товара в каталоге и получение актуальной цены из product-service
            ProductDetailsResponse product = productClient.getPublishedProduct(itemReq.stockId());
            BigDecimal itemPrice = product.price().setScale(2, RoundingMode.HALF_UP);

            // Fail-fast проверка цены позиции до обращения к складу: защита колонки order_items.price NUMERIC(12, 2)
            if (itemPrice.compareTo(MAX_ORDER_AMOUNT) > 0) {
                throw new IllegalArgumentException("Item price exceeds maximum allowed limit");
            }

            OrderItem item = OrderItem.builder()
                    .stockId(itemReq.stockId())
                    .quantity(itemReq.quantity())
                    .price(itemPrice)
                    .build();

            order.addItem(item);

            BigDecimal itemTotal = itemPrice
                    .multiply(BigDecimal.valueOf(itemReq.quantity()))
                    .setScale(2, RoundingMode.HALF_UP);
            totalAmount = totalAmount.add(itemTotal);

            // Fail-fast защита от переполнения колонки orders.total_amount NUMERIC(12, 2) до вызова gRPC
            if (itemTotal.compareTo(MAX_ORDER_AMOUNT) > 0 || totalAmount.compareTo(MAX_ORDER_AMOUNT) > 0) {
                throw new IllegalArgumentException("Order total amount exceeds maximum allowed limit");
            }
        }

        order.setTotalAmount(totalAmount.setScale(2, RoundingMode.HALF_UP));

        // 2. SAGA действие: Синхронный вызов inventory-service по gRPC (вне транзакции БД)
        boolean stockReserved;
        try {
            stockReserved = inventoryGrpcClient.reserveStock(orderId.toString(), order.getItems());
        } catch (ServiceUnavailableException ex) {
            // При таймауте или обрыву сервер склада мог успеть зафиксировать бронь перед обрывом,
            // поэтому фиксируем отложенную компенсацию в Outbox
            if (isAmbiguousGrpcFailure(ex)) {
                log.warn("Ambiguous gRPC failure for orderId={}. Scheduling RELEASE_STOCK compensation", orderId);
                outboxCompensationService.scheduleReleaseStock(orderId.toString());
            }
            throw ex;
        }

        // Выполняем сохранения не удачной попытки резервации заказа в Outbox в транзакции
        if (!stockReserved) {
            return transactionTemplate.execute(txStatus -> {
                log.warn("SAGA: Inventory reservation failed for orderId={}. Cancelling order...", orderId);

                order.setStatus(OrderStatus.CANCELLED);
                order.setCancelReason("Insufficient stock or unavailable");

                Order savedCancelledOrder = orderRepository.save(order);
                saveOrderStatusChangedOutboxMessage(
                        savedCancelledOrder,
                        OrderStatus.NEW.name(),
                        OrderStatus.CANCELLED.name(),
                        savedCancelledOrder.getCancelReason()
                );
                return mapToOrderResponse(savedCancelledOrder);
            });
        }

        // 3. Короткая транзакция БД после успешного резервирования.
        // AtomicBoolean гарантирует однократный вызов компенсации
        // (либо при исключении из tx, либо в afterCompletion внешней tx)
        AtomicBoolean compensationTriggered = new AtomicBoolean(false);
        try {
            return transactionTemplate.execute(txStatus -> {
                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int status) {
                            if (status != STATUS_COMMITTED &&
                                    compensationTriggered.compareAndSet(false, true)) {
                                log.warn("Transaction did not commit (status={}) for orderId={}, triggering SAGA compensation",
                                        status, orderId);
                                compensateStockRelease(orderId.toString());
                            }
                            TransactionSynchronization.super.afterCompletion(status);
                        }
                    });
                }

                order.setStatus(OrderStatus.RESERVED);
                Order reservedOrder = orderRepository.saveAndFlush(order);
                log.info("Order successfully created and reserved with orderId={}", reservedOrder.getId());

                savedOrderCreatedOutboxMessage(reservedOrder);
                outboxMessageRepository.flush();

                return mapToOrderResponse(reservedOrder);
            });
        } catch (Exception ex) {
            log.error("Failed to save order with orderId={} in DB after stock reservation. Use SAGA compensation", orderId, ex);
            if (compensationTriggered.compareAndSet(false, true)) {
                compensateStockRelease(orderId.toString());
            }
            throw ex;
        }
    }

    /**
     * SAGA компенсация: Отмена заказа и снятие брони
     */
    @Transactional
    public OrderResponse cancelOrder(UUID orderId, UUID userId, String reason) {
        log.info("Attempting to cancel order with orderId={} by userId={}, reason={}", orderId, userId, reason);

        Order order = orderRepository.findByIdAndUserIdWithLock(orderId, userId)
                .orElseThrow(() -> new NoSuchElementException("Order not found with id=" + orderId));

        // Повторный вызов отмены для уже отмененного заказа оставляем идемпотентным
        if (order.getStatus() == OrderStatus.CANCELLED) {
            log.warn("Order {} is already cancelled", orderId);
            return mapToOrderResponse(order);
        }

        // Отгруженный или завершенный заказ нельзя отменить без отдельного процесса возврата
        if (order.getStatus() == OrderStatus.SHIPPED || order.getStatus() == OrderStatus.COMPLETED) {
            throw new IllegalStateException(
                    "Order " + orderId + " cannot be cancelled from status " + order.getStatus()
            );
        }

        OrderStatus oldStatus = order.getStatus();

        // 1. Если заказ держал бронь на складе — пробуем снять её синхронно;
        // если склад недоступен, сохраняем задачу RELEASE_STOCK в Outbox в той же транзакции отмены
        if (oldStatus == OrderStatus.RESERVED || oldStatus == OrderStatus.PAID) {
            boolean released = inventoryGrpcClient.releaseStock(orderId.toString());
            if (!released) {
                log.warn("Failed to release stock synchronously for orderId={}. Saving RELEASE_STOCK task to Outbox",
                        orderId);
                savedOutboxMessage(
                        RELEASE_STOCK_TOPIC,
                        orderId.toString(),
                        Map.of("orderId", orderId.toString())
                );
            }
        }

        // 2. Обновляем статус заказа
        order.setStatus(OrderStatus.CANCELLED);
        order.setCancelReason(reason != null ? reason : "Cancelled by user");
        order.setUpdatedAt(Instant.now());
        Order savedOrder = orderRepository.save(order);

        // 3. Сохраняем событие об изменение статуса в Outbox
        saveOrderStatusChangedOutboxMessage(
                savedOrder,
                oldStatus.name(),
                OrderStatus.CANCELLED.name(),
                savedOrder.getCancelReason()
        );
        log.info("Order {} cancelled successfully", orderId);
        return mapToOrderResponse(savedOrder);
    }

    /**
     * Получение информации о заказе
     */
    @Transactional(readOnly = true)
    public OrderResponse getOrderById(UUID orderId, UUID userId) {
        Order order = orderRepository.findByIdAndUserId(orderId, userId)
                .orElseThrow(() -> new NoSuchElementException("Order not found with id=" + orderId));
        return mapToOrderResponse(order);
    }

    /**
     * Получение истории заказов пользователя
     */
    @Transactional(readOnly = true)
    public Page<OrderResponse> getUserOrders(UUID userId, Pageable pageable) {
        return orderRepository.findAllByUserId(userId, pageable)
                .map(this::mapToOrderResponse);
    }

    /**
     * Оплата заказа владельцем: RESERVED -> PAID
     */
    @Transactional
    public OrderResponse payOrder(UUID orderId, UUID userId) {
        log.info("Processing payment for orderId={}, userId={}", orderId, userId);

        Order order = orderRepository.findByIdAndUserIdWithLock(orderId, userId)
                .orElseThrow(() -> new NoSuchElementException("Order not found with id=" + orderId));

        return transitionOrderStatus(order, OrderStatus.RESERVED, OrderStatus.PAID, "Order paid");
    }

    /**
     * Передача заказа в доставку менеджером/администратором: PAID -> SHIPPED
     */
    @Transactional
    public OrderResponse shipOrder(UUID orderId) {
        log.info("Shipping order for orderId={}", orderId);

        Order order = orderRepository.findByIdWithLock(orderId)
                .orElseThrow(() -> new NoSuchElementException("Order not found with id=" + orderId));

        return transitionOrderStatus(order, OrderStatus.PAID, OrderStatus.SHIPPED, "Order shipped");
    }

    /**
     * Завершение заказа менеджером/администратором: SHIPPED -> COMPLETED.
     * Валидация статуса выполняется строго ДО gRPC-вызова CommitStock, чтобы при невалидном статусе
     * случайно не записать резерв со склада.
     */
    @Transactional
    public OrderResponse completeOrder(UUID orderId) {
        log.info("Completing order for orderId={}", orderId);

        Order order = orderRepository.findByIdWithLock(orderId)
                .orElseThrow(() -> new NoSuchElementException("Order not found with id=" + orderId));

        if (order.getStatus() != OrderStatus.SHIPPED) {
            throw new IllegalStateException(
                    "Invalid order transition for orderId=" + orderId
                            + ": cannot transition from " + order.getStatus() + " to " + OrderStatus.COMPLETED
                            + " (expected " + OrderStatus.SHIPPED + ")"
            );
        }

        // Финальное списание резерва со склада перед фиксацией COMPLETED
        inventoryGrpcClient.commitStock(orderId.toString());

        return transitionOrderStatus(order, OrderStatus.SHIPPED, OrderStatus.COMPLETED, "Order completed");
    }

    /**
     * Единый метод переходов конечного автомата заказа с обновлением БД и записью события в Outbox
     */
    private OrderResponse transitionOrderStatus(
            Order order,
            OrderStatus expectedStatus,
            OrderStatus targetStatus,
            String reason) {
        if (order.getStatus() != expectedStatus) {
            throw new IllegalStateException(
                    "Invalid order transition for orderId=" + order.getId()
                            + ": cannot transition from " + order.getStatus() + " to " + targetStatus
                            + " (expected " + expectedStatus + ")"
            );
        }

        OrderStatus oldStatus = order.getStatus();
        order.setStatus(targetStatus);
        order.setUpdatedAt(Instant.now());

        Order savedOrder = orderRepository.saveAndFlush(order);
        saveOrderStatusChangedOutboxMessage(savedOrder, oldStatus.name(), targetStatus.name(), reason);

        log.info("Order {} transitioned from {} to {}", order.getId(), oldStatus, targetStatus);
        return mapToOrderResponse(savedOrder);
    }

    private void saveOrderStatusChangedOutboxMessage(Order order, String oldStatus, String newStatus, String reason) {
        OrderStatusChangedPayload payload = OrderStatusChangedPayload.builder()
                .eventId(UUID.randomUUID())
                .orderId(order.getId())
                .userId(order.getUserId())
                .userEmail(order.getUserEmail() != null ? order.getUserEmail() : "")
                .oldStatus(oldStatus)
                .newStatus(newStatus)
                .reason(reason)
                .updatedAt(Instant.now())
                .build();

        savedOutboxMessage(ORDER_STATUS_CHANGED_TOPIC, order.getId().toString(), payload);
    }

    private void savedOrderCreatedOutboxMessage(Order order) {
        List<OrderCreatedPayload.OrderItemPayload> items = order.getItems().stream()
                .map(item -> OrderCreatedPayload.OrderItemPayload.builder()
                        .stockId(item.getStockId())
                        .quantity(item.getQuantity())
                        .price(item.getPrice())
                        .build())
                .toList();

        OrderCreatedPayload payload = OrderCreatedPayload.builder()
                .eventId(UUID.randomUUID())
                .orderId(order.getId())
                .userId(order.getUserId())
                .userEmail(order.getUserEmail() != null ? order.getUserEmail() : "")
                .totalAmount(order.getTotalAmount())
                .status(order.getStatus().name())
                .items(items)
                .createdAt(order.getCreatedAt() != null ? order.getCreatedAt() : Instant.now())
                .build();

        savedOutboxMessage(ORDER_CREATED_TOPIC, order.getId().toString(), payload);
    }

    private void savedOutboxMessage(String topic, String aggregateId, Object payload) {
        try {
            String jsonPayload = objectMapper.writeValueAsString(payload);

            OutboxMessage outboxMessage = OutboxMessage.builder()
                    .aggregateType(AGGREGATE_TYPE_ORDER)
                    .aggregateId(aggregateId)
                    .traceparent(outboxTraceHelper.captureTraceparent())
                    .topic(topic)
                    .payload(jsonPayload)
                    .status(OutboxStatus.PENDING)
                    .build();

            outboxMessageRepository.save(outboxMessage);
            log.debug("Outbox message saved for aggregateId={}, topic={}", aggregateId, topic);
        } catch (JsonProcessingException ex) {
            log.error("Failed to serialize outbox payload for aggregateId={}", aggregateId, ex);
            throw new RuntimeException("Error serializing outbox event", ex);
        }
    }

    private OrderResponse mapToOrderResponse(Order order) {
        List<OrderItemResponse> items = order.getItems().stream()
                .map(item -> OrderItemResponse.builder()
                        .id(item.getId())
                        .stockId(item.getStockId())
                        .quantity(item.getQuantity())
                        .price(item.getPrice())
                        .build())
                .toList();

        return OrderResponse.builder()
                .id(order.getId())
                .userId(order.getUserId())
                .status(order.getStatus())
                .totalAmount(order.getTotalAmount())
                .cancelReason(order.getCancelReason())
                .items(items)
                .createdAt(order.getCreatedAt())
                .updatedAt(order.getUpdatedAt())
                .build();
    }

    /**
     * Проверяет цепочку причин исключения (превышение 3с таймаута).
     */
    private boolean isAmbiguousGrpcFailure(Throwable ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof StatusRuntimeException statusEx) {
                Status.Code code = statusEx.getStatus().getCode();
                if (code == Status.Code.DEADLINE_EXCEEDED
                        || code == Status.Code.UNKNOWN
                        || code == Status.Code.CANCELLED) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * Пытается синхронно снять бронь на складе; если склад недоступен,
     * ставит задачу RELEASE_STOCK в Outbox через независимую транзакцию REQUIRES_NEW.
     */
    private void compensateStockRelease(String orderId) {
        boolean released = inventoryGrpcClient.releaseStock(orderId);
        if (!released) {
            outboxCompensationService.scheduleReleaseStock(orderId);
        }
    }
}
