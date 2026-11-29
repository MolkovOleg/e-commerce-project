package com.ecommerce.orderservice.service;

import com.ecommerce.orderservice.client.ProductClient;
import com.ecommerce.orderservice.client.ProductDetailsResponse;
import com.ecommerce.orderservice.domain.Order;
import com.ecommerce.orderservice.domain.OrderStatus;
import com.ecommerce.orderservice.domain.OutboxMessage;
import com.ecommerce.orderservice.domain.OutboxStatus;
import com.ecommerce.orderservice.dto.CreateOrderRequest;
import com.ecommerce.orderservice.dto.OrderItemRequest;
import com.ecommerce.orderservice.dto.OrderResponse;
import com.ecommerce.orderservice.grpc.InventoryGrpcClient;
import com.ecommerce.orderservice.repository.OrderRepository;
import com.ecommerce.orderservice.repository.OutboxMessageRepository;
import com.ecommerce.orderservice.scheduler.OutboxScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = "outbox.scheduler.fixed-delay=9999999")
@Testcontainers
class OrderServiceIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private OrderService orderService;

    @Autowired
    private OutboxScheduler outboxScheduler;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OutboxMessageRepository outboxMessageRepository;

    @MockBean
    private InventoryGrpcClient inventoryGrpcClient;

    @MockBean
    private ProductClient productClient;

    @MockBean
    private KafkaTemplate<String, Object> kafkaTemplate;

    @BeforeEach
    void setUp() {
        outboxMessageRepository.deleteAll();
        orderRepository.deleteAll();

        when(productClient.getPublishedProduct("SKU-100")).thenReturn(
                new ProductDetailsResponse("SKU-100",
                        "Product 100",
                        new BigDecimal("1500.00"),
                        "PUBLISHED")
        );

        when(productClient.getPublishedProduct("SKU-200")).thenReturn(
                new ProductDetailsResponse("SKU-200",
                        "Product 200",
                        new BigDecimal("2000.00"),
                        "PUBLISHED")
        );

        when(productClient.getPublishedProduct("SKU-SAGA-ORDER")).thenReturn(
                new ProductDetailsResponse("SKU-SAGA-ORDER",
                        "Product SAGA",
                        new BigDecimal("3500.00"),
                        "PUBLISHED")
        );

        when(productClient.getPublishedProduct("SKU-PUBLISH-100")).thenReturn(
                new ProductDetailsResponse("SKU-PUBLISH-100",
                        "Product Publish",
                        new BigDecimal("1500.00"),
                        "PUBLISHED")
        );
    }

    @Test
    @DisplayName("Создание заказа: успешный резерв gRPC -> заказ в статусе RESERVED и событие в Outbox")
    void createOrderShouldPersistOrderAndOutboxEventWhenStockReserved() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 2, new BigDecimal("1500.00")),
                new OrderItemRequest("SKU-200", 1, new BigDecimal("2000.00"))
        ));

        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenReturn(true);

        OrderResponse response = orderService.createOrder(userId, request);

        // 1. Проверяем сущность заказа в реальной БД PostgreSQL
        assertThat(response).isNotNull();
        assertThat(response.status()).isEqualTo(OrderStatus.RESERVED);
        assertThat(response.totalAmount()).isEqualByComparingTo("5000.00");

        Order savedOrder = orderRepository.findById(response.id()).orElseThrow();
        assertThat(savedOrder.getStatus()).isEqualTo(OrderStatus.RESERVED);
        assertThat(savedOrder.getTotalAmount()).isEqualByComparingTo("5000.00");

        OrderResponse fetchOrder = orderService.getOrderById(response.id(), userId);
        assertThat(fetchOrder.items()).hasSize(2);

        // 2. Проверяем сохранение Transactional Outbox события
        List<OutboxMessage> outboxMessages = outboxMessageRepository.findAll();
        assertThat(outboxMessages).hasSize(1);

        OutboxMessage outboxMessage = outboxMessages.getFirst();
        assertThat(outboxMessage.getTopic()).isEqualTo(OrderService.ORDER_CREATED_TOPIC);
        assertThat(outboxMessage.getAggregateId()).isEqualTo(response.id().toString());
        assertThat(outboxMessage.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(outboxMessage.getPayload()).contains(response.id().toString());
    }

    @Test
    @DisplayName("Создание заказа: отказ склада по gRPC -> заказ CANCELLED, Outbox принимает отмененный заказ")
    void createOrderShouldCancelOrderWithoutOutboxWhenStockUnavailable() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 2, new BigDecimal("1500.00"))
        ));

        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenReturn(false);

        OrderResponse response = orderService.createOrder(userId, request);

        assertThat(response.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(response.cancelReason()).isEqualTo("Insufficient stock or unavailable");

        Order savedOrder = orderRepository.findById(response.id()).orElseThrow();
        assertThat(savedOrder.getStatus()).isEqualTo(OrderStatus.CANCELLED);

        List<OutboxMessage> outboxMessages = outboxMessageRepository.findAll();
        assertThat(outboxMessages).hasSize(1);

        OutboxMessage message = outboxMessages.getFirst();
        assertThat(message.getTopic()).isEqualTo(OrderService.ORDER_STATUS_CHANGED_TOPIC);
        assertThat(message.getPayload()).contains("NEW", "CANCELLED", "Insufficient stock or unavailable");

    }

    @Test
    @DisplayName("SAGA отмена: отмена заказа -> вызов releaseStock gRPC и Outbox событие status-changed")
    void cancelOrderShouldCompensateStockAndSaveStatusChangedOutbox() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-SAGA-ORDER", 1, new BigDecimal("3500.00"))
        ));

        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenReturn(true);
        OrderResponse createResponse = orderService.createOrder(userId, request);

        // Очистка Outbox после создания, чтобы изолировано проверить событие отмены
        outboxMessageRepository.deleteAll();

        when(inventoryGrpcClient.releaseStock(createResponse.id().toString())).thenReturn(true);
        OrderResponse cancelResponse = orderService.cancelOrder(createResponse.id(), userId, "Test reason");

        // 1. Проверяем компенсацию склада
        verify(inventoryGrpcClient).releaseStock(createResponse.id().toString());
        assertThat(cancelResponse.status()).isEqualTo(OrderStatus.CANCELLED);

        // 2. Проверяем статус в БД
        Order orderInDB = orderRepository.findById(createResponse.id()).orElseThrow();
        assertThat(orderInDB.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(orderInDB.getCancelReason()).isEqualTo("Test reason");

        // 3. Проверяем Outbox событие изменения заказа
        List<OutboxMessage> outboxMessages = outboxMessageRepository.findAll();
        assertThat(outboxMessages).hasSize(1);

        OutboxMessage outboxMessage = outboxMessages.getFirst();
        assertThat(outboxMessage.getTopic()).isEqualTo(OrderService.ORDER_STATUS_CHANGED_TOPIC);
        assertThat(outboxMessage.getAggregateId()).isEqualTo(createResponse.id().toString());
        assertThat(outboxMessage.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(outboxMessage.getPayload()).contains("CANCELLED");
    }

    @Test
    @DisplayName("Outbox Scheduler: обработка PENDING сообщений и перевод статуса в SENT")
    void outboxSchedulerShouldPublishPendingMessageAndMarkAsSent() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-PUBLISH-100", 1, new BigDecimal("1500.00"))
        ));

        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenReturn(true);
        when(kafkaTemplate.send(anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        orderService.createOrder(userId, request);

        // Проверка состояния статуса заказа до процесса считывания слушателем
        List<OutboxMessage> pendingMessages = outboxMessageRepository.findAll();
        assertThat(pendingMessages).hasSize(1);
        assertThat(pendingMessages.getFirst().getStatus()).isEqualTo(OutboxStatus.PENDING);

        // Запуск слушателя
        outboxScheduler.processOutboxMessages();

        // Проверка вызова KafkaTemplate
        verify(kafkaTemplate).send(
                eq(OrderService.ORDER_CREATED_TOPIC),
                eq(pendingMessages.getFirst().getAggregateId()),
                any()
        );

        // Проверяем обновление статуса в БД
        OutboxMessage processedMessage =
                outboxMessageRepository.findById(
                        pendingMessages.getFirst().getId()).orElseThrow();
        assertThat(processedMessage.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(processedMessage.getProcessedAt()).isNotNull();
    }

    @Test
    @DisplayName("SAGA отмена при недоступном складе: сохранение release-stock в Outbox и последующее выполнение через OutboxScheduler")
    void testCancelOrderWhenInventoryDownShouldScheduleAndProcessReleaseOutbox() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-SAGA-ORDER", 1, null)
        ));

        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenReturn(true);
        OrderResponse createResponse = orderService.createOrder(userId, request);

        outboxMessageRepository.deleteAll();

        // 1. Склад лежит во время отмены заказа -> releaseStock возвращает false
        when(inventoryGrpcClient.releaseStock(createResponse.id().toString())).thenReturn(false);
        OrderResponse cancelResponse = orderService.cancelOrder(createResponse.id(), userId, "Inventory down");
        assertThat(cancelResponse.status()).isEqualTo(OrderStatus.CANCELLED);

        List<OutboxMessage> pending = outboxMessageRepository.findAll();
        assertThat(pending).extracting(OutboxMessage::getTopic)
                .containsExactlyInAnyOrder(
                        OrderService.RELEASE_STOCK_TOPIC,
                        OrderService.ORDER_STATUS_CHANGED_TOPIC
                );

        // 2. Склад поднялся -> OutboxScheduler выполняет отложенное снятие брони и шлет событие в Kafka
        when(inventoryGrpcClient.releaseStock(createResponse.id().toString())).thenReturn(true);
        when(kafkaTemplate.send(anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        outboxScheduler.processOutboxMessages();

        List<OutboxMessage> processed = outboxMessageRepository.findAll();
        assertThat(processed).allSatisfy(msg -> assertThat(msg.getStatus()).isEqualTo(OutboxStatus.SENT));
    }

    @Test
    @DisplayName("Полный жизненный цикл заказа: RESERVED -> PAID -> SHIPPED -> COMPLETED + CommitStock + 4 события Outbox")
    void fullOrderLifecycleShouldCompleteOrderAndPersistOutboxEvents() {
        UUID userId = UUID.randomUUID();

        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 1, null)
        ));

        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenReturn(true);

        OrderResponse created = orderService.createOrder(userId, request);
        assertThat(created.status()).isEqualTo(OrderStatus.RESERVED);

        OrderResponse paid = orderService.payOrder(created.id(), userId);
        assertThat(paid.status()).isEqualTo(OrderStatus.PAID);

        OrderResponse shipped = orderService.shipOrder(paid.id());
        assertThat(shipped.status()).isEqualTo(OrderStatus.SHIPPED);

        OrderResponse completed = orderService.completeOrder(shipped.id());
        assertThat(completed.status()).isEqualTo(OrderStatus.COMPLETED);

        verify(inventoryGrpcClient).commitStock(shipped.id().toString());

        Order orderInDb = orderRepository.findById(completed.id()).orElseThrow();
        assertThat(orderInDb.getStatus()).isEqualTo(OrderStatus.COMPLETED);

        List<OutboxMessage> outboxMessages = outboxMessageRepository.findAll();
        assertThat(outboxMessages).hasSize(4);
        assertThat(outboxMessages).extracting(OutboxMessage::getTopic)
                .containsExactlyInAnyOrder(
                        OrderService.ORDER_CREATED_TOPIC,
                        OrderService.ORDER_STATUS_CHANGED_TOPIC,
                        OrderService.ORDER_STATUS_CHANGED_TOPIC,
                        OrderService.ORDER_STATUS_CHANGED_TOPIC
                );
    }

    @Test
    @DisplayName("Outbox Backoff: сбой Kafka оставляет PENDING с nextRetryAt, повтор отправляет после наступления срока")
    void outboxSchedulerShouldBackoffOnFailureAndRetryWhenNextRetryAtReached() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-PUBLISH-100", 1, null)
        ));

        when(inventoryGrpcClient.reserveStock(anyString(), anyList())).thenReturn(true);
        orderService.createOrder(userId, request);

        // 1. Kafka недоступна -> остается PENDING, retryCount = 1, nextRetryAt сдвигается в будущее
        when(kafkaTemplate.send(anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Broker down")));
        outboxScheduler.processOutboxMessages();

        OutboxMessage afterFailure = outboxMessageRepository.findAll().getFirst();
        assertThat(afterFailure.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(afterFailure.getRetryCount()).isEqualTo(1);
        assertThat(afterFailure.getNextRetryAt()).isAfter(Instant.now());

        // 2. Следующий тик: время nextRetryAt еще не пришло -> повторной отправки Kafka не должно быть
        outboxScheduler.processOutboxMessages();
        verify(kafkaTemplate, times(1)).send(anyString(), anyString(), any());

        // 3. Время nextRetryAt наступило и Kafka поднялась -> сообщение отправлено (SENT)
        afterFailure.setNextRetryAt(Instant.now().minusSeconds(1));
        outboxMessageRepository.saveAndFlush(afterFailure);

        when(kafkaTemplate.send(anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        outboxScheduler.processOutboxMessages();

        OutboxMessage afterRecovery = outboxMessageRepository.findById(afterFailure.getId()).orElseThrow();
        assertThat(afterRecovery.getStatus()).isEqualTo(OutboxStatus.SENT);
        verify(kafkaTemplate, times(2)).send(anyString(), anyString(), any());
    }
}
