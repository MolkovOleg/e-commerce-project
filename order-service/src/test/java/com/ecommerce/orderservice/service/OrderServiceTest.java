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
import com.ecommerce.orderservice.dto.OrderItemRequest;
import com.ecommerce.orderservice.dto.OrderResponse;
import com.ecommerce.orderservice.grpc.InventoryGrpcClient;
import com.ecommerce.orderservice.repository.OrderRepository;
import com.ecommerce.orderservice.repository.OutboxMessageRepository;
import com.ecommerce.orderservice.scheduler.OutboxTraceHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    @Mock
    private OrderRepository orderRepository;
    @Mock
    private OutboxMessageRepository outboxMessageRepository;
    @Mock
    private OutboxCompensationService outboxCompensationService;
    @Mock
    private InventoryGrpcClient inventoryGrpcClient;
    @Mock
    private ProductClient productClient;
    private OrderService orderService;

    @BeforeEach
    void setUp() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        TransactionTemplate transactionTemplate = new TransactionTemplate() {
            @Override
            public @Nullable <T> T execute(TransactionCallback<T> action) throws TransactionException {
                return action.doInTransaction(new SimpleTransactionStatus());
            }
        };
        orderService = new OrderService(
                outboxCompensationService,
                orderRepository,
                outboxMessageRepository,
                new OutboxTraceHelper(Tracer.NOOP, Propagator.NOOP),
                inventoryGrpcClient,
                productClient,
                objectMapper,
                transactionTemplate
        );
    }

    @Test
    @DisplayName("Успешное создание заказа: резервирование товара по gRPC и реализация Transactional Outbox Pattern")
    void createOrderShouldReserveStockAndSaveOrderAndOutboxWhenStockAvailable() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(new OrderItemRequest(
                        "SKU-100", 100, new BigDecimal("200.00")
                )));

        when(productClient.getPublishedProduct("SKU-100")).thenReturn(
                new ProductDetailsResponse(
                        "SKU-100",
                        "Product-100",
                        new BigDecimal("200.00"),
                        "PUBLISHED")
        );
        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenReturn(true);
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(i -> i.getArgument(0));

        OrderResponse response = orderService.createOrder(userId, request);

        assertThat(response.status()).isEqualTo(OrderStatus.RESERVED);
        assertThat(response.totalAmount()).isEqualByComparingTo("20000.00");
        assertThat(response.items()).hasSize(1);

        ArgumentCaptor<OutboxMessage> outboxCaptor = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(outboxMessageRepository).save(outboxCaptor.capture());

        OutboxMessage savedOutboxMessage = outboxCaptor.getValue();
        assertThat(savedOutboxMessage.getTopic()).isEqualTo(OrderService.ORDER_CREATED_TOPIC);
        assertThat(savedOutboxMessage.getAggregateId()).isEqualTo(response.id().toString());
        assertThat(savedOutboxMessage.getStatus()).isEqualTo(OutboxStatus.PENDING);
    }

    @Test
    @DisplayName("Неуспешное создание заказа: пометка статуса заказа CANCELLED")
    void createOrderShouldCancelOrderWhenOutboxIsCancelled() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(new OrderItemRequest(
                        "SKU-100", 100, new BigDecimal("200.00")
                )));

        when(productClient.getPublishedProduct("SKU-100")).thenReturn(
                new ProductDetailsResponse(
                        "SKU-100",
                        "Product-100",
                        new BigDecimal("200.00"),
                        "PUBLISHED")
        );
        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenReturn(false);
        when(orderRepository.save(any(Order.class))).thenAnswer(i -> i.getArgument(0));

        orderService.createOrder(userId, request);

        ArgumentCaptor<OutboxMessage> outboxCaptor = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(outboxMessageRepository).save(outboxCaptor.capture());

        OutboxMessage outboxMessage = outboxCaptor.getValue();
        assertThat(outboxMessage.getTopic()).isEqualTo(OrderService.ORDER_STATUS_CHANGED_TOPIC);
        assertThat(outboxMessage.getPayload()).contains("NEW", "CANCELLED", "Insufficient stock or unavailable");

    }

    @Test
    @DisplayName("Создание заказа: товар не найден в каталоге и выбрасывает NoSuchElementException")
    void createOrderShouldThrowExceptionWhenProductNotFound() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(new OrderItemRequest("UNKNOWN-SKU", 1, null))
        );

        when(productClient.getPublishedProduct("UNKNOWN-SKU"))
                .thenThrow(new NoSuchElementException("Product not found with id=UNKNOWN-SKU"));

        assertThatThrownBy(() -> orderService.createOrder(userId, request))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("UNKNOWN-SKU");
    }

    @Test
    @DisplayName("Отмена заказа: возвращение кол-ва товара и сохранения нового статуса в Outbox")
    void cancelOrderShouldReleaseStockAndSaveOutboxWhenOrderIsReserved() {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        Order existingOrder = Order.builder()
                .id(orderId)
                .userId(userId)
                .status(OrderStatus.RESERVED)
                .totalAmount(new BigDecimal("200.00"))
                .build();

        when(orderRepository.findByIdAndUserIdWithLock(orderId, userId)).thenReturn(Optional.of(existingOrder));
        when(orderRepository.save(any(Order.class))).thenAnswer(i -> i.getArgument(0));
        when(inventoryGrpcClient.releaseStock(orderId.toString())).thenReturn(true);

        OrderResponse response = orderService.cancelOrder(orderId, userId, null);

        assertThat(response.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(response.cancelReason()).isEqualTo("Cancelled by user");

        verify(inventoryGrpcClient).releaseStock(orderId.toString());

        ArgumentCaptor<OutboxMessage> outboxCaptor = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(outboxMessageRepository).save(outboxCaptor.capture());

        assertThat(outboxCaptor.getValue().getTopic()).isEqualTo(OrderService.ORDER_STATUS_CHANGED_TOPIC);
        assertThat(outboxCaptor.getValue().getPayload()).contains("Cancelled by user");
    }

    @Test
    @DisplayName("Отмена заказа: выброс ошибки NoSuchElementException если товар не найден")
    void cancelOrderShouldThrowNoSuchElementExceptionWhenOutboxIsNotFound() {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        when(orderRepository.findByIdAndUserIdWithLock(orderId, userId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> orderService.cancelOrder(orderId, userId, "Test reason"))
                .isInstanceOf(NoSuchElementException.class);

        verify(inventoryGrpcClient, never()).releaseStock(anyString());
        verify(outboxMessageRepository, never()).save(any(OutboxMessage.class));
    }

    @Test
    @DisplayName("Отмена заказа: повторная отмена CANCELLED заказа идемпотентна")
    void cancelOrderShouldBeIdempotentWhenAlreadyCancelled() {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        Order cancelledOrder = Order.builder()
                .id(orderId)
                .userId(userId)
                .status(OrderStatus.CANCELLED)
                .cancelReason("Earlier cancel")
                .totalAmount(new BigDecimal("200.00"))
                .build();

        when(orderRepository.findByIdAndUserIdWithLock(orderId, userId))
                .thenReturn(Optional.of(cancelledOrder));

        OrderResponse response = orderService.cancelOrder(orderId, userId, "Retry cancel");

        assertThat(response.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(response.cancelReason()).isEqualTo("Earlier cancel");
        verifyNoInteractions(inventoryGrpcClient, outboxMessageRepository);
    }

    @Test
    @DisplayName("Отмена заказа: заказ в статусе SHIPPED/COMPLETED -> IllegalStateException (409 Conflict)")
    void cancelOrderShouldThrowConflictWhenOrderIsShipped() {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        Order shippedOrder = Order.builder()
                .id(orderId)
                .userId(userId)
                .status(OrderStatus.SHIPPED)
                .totalAmount(new BigDecimal("200.00"))
                .build();

        when(orderRepository.findByIdAndUserIdWithLock(orderId, userId))
                .thenReturn(Optional.of(shippedOrder));

        assertThatThrownBy(() -> orderService.cancelOrder(orderId, userId, "Too late"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SHIPPED");
    }

    @Test
    @DisplayName("Получение заказа по ID: успешный возврат OrderResponse")
    void getOrderByIdShouldReturnOrderResponseWhenOrderExists() {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID orderItemId = UUID.randomUUID();

        Order order = Order.builder()
                .id(orderId)
                .userId(userId)
                .status(OrderStatus.RESERVED)
                .totalAmount(new BigDecimal("200.00"))
                .build();

        OrderItem item = OrderItem.builder()
                .stockId("SKU-100")
                .id(orderItemId)
                .quantity(2)
                .price(new BigDecimal("200.00"))
                .build();

        order.addItem(item);

        when(orderRepository.findByIdAndUserId(orderId, userId)).thenReturn(Optional.of(order));

        OrderResponse response = orderService.getOrderById(orderId, userId);

        assertThat(response.id()).isEqualTo(orderId);
        assertThat(response.userId()).isEqualTo(userId);
        assertThat(response.status()).isEqualTo(OrderStatus.RESERVED);
        assertThat(response.totalAmount()).isEqualByComparingTo("200.00");
        assertThat(response.items()).hasSize(1);
    }

    @Test
    @DisplayName("Получение заказа по ID: выброс NoSuchElementException если заказ не найден")
    void getOrderByIdShouldThrowNoSuchElementExceptionWhenOrderNotFound() {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        when(orderRepository.findByIdAndUserId(orderId, userId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> orderService.getOrderById(orderId, userId))
                .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    @DisplayName("Получение списка заказа пользователя: возврат страницы с заказами")
    void getUserOrdersShouldReturnPagedOrderResponses() {
        UUID userId = UUID.randomUUID();
        Pageable pageable = PageRequest.of(0, 10);

        Order firstOrder = Order.builder()
                .id(UUID.randomUUID())
                .userId(userId)
                .status(OrderStatus.RESERVED)
                .totalAmount(new BigDecimal("200.00"))
                .build();

        Order secondtOrder = Order.builder()
                .id(UUID.randomUUID())
                .userId(userId)
                .status(OrderStatus.CANCELLED)
                .totalAmount(new BigDecimal("100.00"))
                .build();

        Page<Order> orderPage = new PageImpl<>(List.of(firstOrder, secondtOrder), pageable, 2);

        when(orderRepository.findAllByUserId(userId, pageable)).thenReturn(orderPage);

        Page<OrderResponse> result = orderService.getUserOrders(userId, pageable);

        assertThat(result.getTotalPages()).isEqualTo(1);
        assertThat(result.getContent()).hasSize(2);
        assertThat(result.getContent().get(0).status()).isEqualTo(OrderStatus.RESERVED);
        assertThat(result.getContent().get(1).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    @DisplayName("Создание закзаза: переполнение NUMERIC(12,2) суммой нескольких товаров -> IllegalArgumentException до вызова gRPC")
    void testCreateOrderShouldThrowWhenTotalAmountExceedNumericLimit() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-1", 1, null),
                new OrderItemRequest("SKU-2", 1, null)
        ));

        when(productClient.getPublishedProduct("SKU-1")).thenReturn(
                new ProductDetailsResponse("SKU-1", "Expensive 1",
                        new BigDecimal("6000000000.00"), "PUBLISHED")
        );
        when(productClient.getPublishedProduct("SKU-2")).thenReturn(
                new ProductDetailsResponse("SKU-2", "Expensive 2",
                        new BigDecimal("6000000000.00"), "PUBLISHED")
        );

        assertThatThrownBy(() -> orderService.createOrder(userId, request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum allowed limit");

        verifyNoInteractions(inventoryGrpcClient);
    }

    @Test
    @DisplayName("Создание заказа: DEADLINE_EXCEEDS от склада -> ServiceUnavailableException и компенсация в Outbox")
    void testCreateOrderShouldScheduleReleaseCompensationOnDeadlineExceeds() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 1, null)
        ));

        when(productClient.getPublishedProduct("SKU-100")).thenReturn(
                new ProductDetailsResponse("SKU-100", "Product 100",
                        new BigDecimal("100.00"), "PUBLISHED"));

        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenThrow(
                new ServiceUnavailableException("Timeout",
                        new StatusRuntimeException(Status.DEADLINE_EXCEEDED)));

        assertThatThrownBy(() -> orderService.createOrder(userId, request))
                .isInstanceOf(ServiceUnavailableException.class);

        verify(outboxCompensationService).scheduleReleaseStock(anyString());
    }

    @Test
    @DisplayName("Создание заказа: UNAVAILABLE от склада -> ServiceUnavailableException без создания компенсации")
    void testCreateOrderShouldThrowServiceUnavailableExceptionWithoutCompensation() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 1, null)
        ));

        when(productClient.getPublishedProduct("SKU-100")).thenReturn(
                new ProductDetailsResponse("SKU-100", "Product 100",
                        new BigDecimal("100.00"), "PUBLISHED")
        );

        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenThrow(
                new ServiceUnavailableException("Down",
                        new StatusRuntimeException(Status.UNAVAILABLE)));

        assertThatThrownBy(() -> orderService.createOrder(userId, request))
                .isInstanceOf(ServiceUnavailableException.class);

        verifyNoInteractions(outboxCompensationService);
    }

    @Test
    @DisplayName("Отмена заказа: при недоступности склада задача release-stock сохраняется в Outbox")
    void testCancelOrderShouldSaveReleaseStockOutboxWhenInventoryUnavailable() {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        Order existingOrder = Order.builder()
                .id(orderId)
                .userId(userId)
                .status(OrderStatus.RESERVED)
                .totalAmount(new BigDecimal("200.00"))
                .build();

        when(orderRepository.findByIdAndUserIdWithLock(orderId, userId)).thenReturn(Optional.of(existingOrder));
        when(inventoryGrpcClient.releaseStock(orderId.toString())).thenReturn(false);
        when(orderRepository.save(any(Order.class))).thenAnswer(i -> i.getArgument(0));

        OrderResponse response = orderService.cancelOrder(orderId, userId, "Inventory down");

        assertThat(response.status()).isEqualTo(OrderStatus.CANCELLED);

        ArgumentCaptor<OutboxMessage> outboxCaptor = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(outboxMessageRepository, times(2)).save(outboxCaptor.capture());

        List<String> topics = outboxCaptor.getAllValues().stream()
                .map(OutboxMessage::getTopic)
                .toList();

        assertThat(topics).containsExactlyInAnyOrder(
                OrderService.RELEASE_STOCK_TOPIC,
                OrderService.ORDER_STATUS_CHANGED_TOPIC
        );
    }

    @Test
    @DisplayName("Оплата заказа: RESERVED -> PAID и событие order.status-changed в Outbox")
    void payOrderShouldTransitionFromReservedToPaidAndSaveOutbox() {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        Order order = Order.builder()
                .id(orderId)
                .userId(userId)
                .status(OrderStatus.RESERVED)
                .totalAmount(new BigDecimal("500.00"))
                .build();

        when(orderRepository.findByIdAndUserIdWithLock(orderId, userId)).thenReturn(Optional.of(order));
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(i -> i.getArgument(0));

        OrderResponse response = orderService.payOrder(orderId, userId);

        assertThat(response.status()).isEqualTo(OrderStatus.PAID);
        ArgumentCaptor<OutboxMessage> outboxCaptor = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(outboxMessageRepository).save(outboxCaptor.capture());

        assertThat(outboxCaptor.getValue().getTopic()).isEqualTo(OrderService.ORDER_STATUS_CHANGED_TOPIC);
        assertThat(outboxCaptor.getValue().getPayload()).contains("RESERVED", "PAID");
    }

    @Test
    @DisplayName("Отгрузка заказа: PAID -> SHIPPED и событие order.status-changed в Outbox")
    void shipOrderShouldTransitionFromPaidToShippedAndSaveOutbox() {
        UUID orderId = UUID.randomUUID();
        Order order = Order.builder()
                .id(orderId)
                .userId(UUID.randomUUID())
                .status(OrderStatus.PAID)
                .totalAmount(new BigDecimal("500.00"))
                .build();

        when(orderRepository.findByIdWithLock(orderId)).thenReturn(Optional.of(order));
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(i -> i.getArgument(0));

        OrderResponse response = orderService.shipOrder(orderId);

        assertThat(response.status()).isEqualTo(OrderStatus.SHIPPED);
        ArgumentCaptor<OutboxMessage> outboxCaptor = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(outboxMessageRepository).save(outboxCaptor.capture());
        assertThat(outboxCaptor.getValue().getPayload()).contains("PAID", "SHIPPED");
    }

    @Test
    @DisplayName("Отгрузка неоплаченного заказа (RESERVED) -> IllegalStateException (409 Conflict)")
    void shipOrderShouldThrowConflictWhenOrderIsNotPaid() {
        UUID orderId = UUID.randomUUID();
        Order order = Order.builder()
                .id(orderId)
                .userId(UUID.randomUUID())
                .status(OrderStatus.RESERVED)
                .totalAmount(new BigDecimal("500.00"))
                .build();

        when(orderRepository.findByIdWithLock(orderId)).thenReturn(Optional.of(order));

        assertThatThrownBy(() -> orderService.shipOrder(orderId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RESERVED");

        verifyNoInteractions(outboxMessageRepository);
    }

    @Test
    @DisplayName("Завершение заказа: вызов gRPC CommitStock, перевод SHIPPED -> COMPLETED и Outbox")
    void completeOrderShouldCommitStockAndTransitionToCompleted() {
        UUID orderId = UUID.randomUUID();
        Order order = Order.builder()
                .id(orderId)
                .userId(UUID.randomUUID())
                .status(OrderStatus.SHIPPED)
                .totalAmount(new BigDecimal("500.00"))
                .build();

        when(orderRepository.findByIdWithLock(orderId)).thenReturn(Optional.of(order));
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(i -> i.getArgument(0));

        OrderResponse response = orderService.completeOrder(orderId);

        assertThat(response.status()).isEqualTo(OrderStatus.COMPLETED);
        verify(inventoryGrpcClient).commitStock(orderId.toString());

        ArgumentCaptor<OutboxMessage> outboxCaptor = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(outboxMessageRepository).save(outboxCaptor.capture());
        assertThat(outboxCaptor.getValue().getPayload()).contains("SHIPPED", "COMPLETED");
    }

    @Test
    @DisplayName("Завершение заказа не из SHIPPED (например, RESERVED) -> IllegalStateException БЕЗ вызова CommitStock")
    void completeOrderShouldNotCallCommitStockWhenOrderIsNotShipped() {
        UUID orderId = UUID.randomUUID();
        Order order = Order.builder()
                .id(orderId)
                .userId(UUID.randomUUID())
                .status(OrderStatus.RESERVED)
                .totalAmount(new BigDecimal("500.00"))
                .build();

        when(orderRepository.findByIdWithLock(orderId)).thenReturn(Optional.of(order));

        assertThatThrownBy(() -> orderService.completeOrder(orderId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RESERVED");

        verifyNoInteractions(inventoryGrpcClient, outboxMessageRepository);
    }

    @Test
    @DisplayName("Завершение заказа при упавшем складе -> ServiceUnavailableException, статус не меняется")
    void completeOrderShouldThrowServiceUnavailableWhenCommitStockFails() {
        UUID orderId = UUID.randomUUID();
        Order order = Order.builder()
                .id(orderId)
                .userId(UUID.randomUUID())
                .status(OrderStatus.SHIPPED)
                .totalAmount(new BigDecimal("500.00"))
                .build();

        when(orderRepository.findByIdWithLock(orderId)).thenReturn(Optional.of(order));
        doThrow(new ServiceUnavailableException("Inventory down"))
                .when(inventoryGrpcClient).commitStock(orderId.toString());

        assertThatThrownBy(() -> orderService.completeOrder(orderId))
                .isInstanceOf(ServiceUnavailableException.class);

        verify(orderRepository, never()).saveAndFlush(any());
        verifyNoInteractions(outboxMessageRepository);
    }

    @Test
    @DisplayName("Проброс userEmail: сохраняется в заказе и попадает в события создания и смены статуса")
    void createAndShipOrderShouldPreserveCustomerEmailInOutboxPayloads() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 1, null)
        ));

        when(productClient.getPublishedProduct("SKU-100")).thenReturn(
                new ProductDetailsResponse("SKU-100", "Product-100",
                        new BigDecimal("200.00"), "PUBLISHED")
        );
        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenReturn(true);
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(i -> i.getArgument(0));

        orderService.createOrder(userId, "buyer@example.com", request);

        ArgumentCaptor<Order> orderCaptor = ArgumentCaptor.forClass(Order.class);
        verify(orderRepository).saveAndFlush(orderCaptor.capture());
        Order createdOrder = orderCaptor.getValue();
        createdOrder.setStatus(OrderStatus.PAID);

        when(orderRepository.findByIdWithLock(createdOrder.getId())).thenReturn(Optional.of(createdOrder));
        orderService.shipOrder(createdOrder.getId());

        ArgumentCaptor<OutboxMessage> outboxCaptor = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(outboxMessageRepository, times(2)).save(outboxCaptor.capture());
        assertThat(outboxCaptor.getAllValues())
                .allSatisfy(msg -> assertThat(msg.getPayload()).contains("buyer@example.com"));
    }

    @Test
    @DisplayName("Создание заказа: UNKNOWN от склада -> ServiceUnavailableException и компенсация в Outbox")
    void testCreateOrderShouldScheduleReleaseCompensationOnUnknownStatus() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 1, null)
        ));

        when(productClient.getPublishedProduct("SKU-100")).thenReturn(
                new ProductDetailsResponse("SKU-100", "Product 100",
                        new BigDecimal("100.00"), "PUBLISHED")
        );

        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenThrow(
                new ServiceUnavailableException("Connection lost",
                        new StatusRuntimeException(Status.UNKNOWN))
        );

        assertThatThrownBy(() -> orderService.createOrder(userId, request))
                .isInstanceOf(ServiceUnavailableException.class);

        verify(outboxCompensationService).scheduleReleaseStock(anyString());
    }
}
