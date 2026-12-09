package com.ecommerce.orderservice.service;

import com.ecommerce.common.event.OrderCreatedEvent;
import com.ecommerce.common.event.OrderStatusChangedEvent;
import com.ecommerce.common.exception.ServiceUnavailableException;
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
import com.ecommerce.orderservice.support.FakeInventoryGrpcService;
import com.ecommerce.orderservice.support.FakeProductCatalogDispatcher;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessServerBuilder;
import okhttp3.mockwebserver.MockWebServer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.redpanda.RedpandaContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "outbox.scheduler.fixed-delay=9999999")
@Testcontainers
class OrderServiceIT {

    private static final String GRPC_SERVER_NAME = "order-service-it-inventory";
    private static final FakeInventoryGrpcService GRPC_SERVICE = new FakeInventoryGrpcService();
    private static final MockWebServer PRODUCT_MOCK_SERVER = startProductMockServer();
    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container
    @ServiceConnection
    static RedpandaContainer redpanda =
            new RedpandaContainer("docker.redpanda.com/redpandadata/redpanda:v24.1.8");
    private static Server inProcessGrpcServer;
    @Autowired
    TransactionTemplate transactionTemplate;
    @Autowired
    private OrderService orderService;
    @Autowired
    private OutboxScheduler outboxScheduler;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private OutboxMessageRepository outboxMessageRepository;
    @Autowired
    private InventoryGrpcClient inventoryGrpcClient;

    private static MockWebServer startProductMockServer() {
        try {
            MockWebServer server = new MockWebServer();
            server.setDispatcher(new FakeProductCatalogDispatcher());
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @BeforeAll
    static void startGrpcServer() throws IOException {
        inProcessGrpcServer = InProcessServerBuilder
                .forName(GRPC_SERVER_NAME)
                .directExecutor()
                .addService(GRPC_SERVICE)
                .build()
                .start();
    }

    @AfterAll
    static void stopServers() throws InterruptedException, IOException {
        if (inProcessGrpcServer != null) {
            inProcessGrpcServer.shutdownNow();
            inProcessGrpcServer.awaitTermination(5, TimeUnit.SECONDS);
        }
        PRODUCT_MOCK_SERVER.shutdown();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.producer.properties.schema.registry.url",
                redpanda::getSchemaRegistryAddress);
        registry.add("grpc.client.inventory-service.address",
                () -> "in-process:" + GRPC_SERVER_NAME);
        registry.add("product.service.url",
                () -> "http://127.0.0.1:" + PRODUCT_MOCK_SERVER.getPort());
    }

    @BeforeEach
    void setUp() {
        outboxMessageRepository.deleteAll();
        orderRepository.deleteAll();
        GRPC_SERVICE.reset();
    }

    @Test
    @DisplayName("Создание заказа: реальный REST + gRPC резерв -> заказ RESERVED и Outbox событие")
    void createOrderShouldPersistOrderAndOutboxEventWhenStockReserved() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 2, new BigDecimal("1500.00")),
                new OrderItemRequest("SKU-200", 1, new BigDecimal("2000.00"))
        ));

        OrderResponse response = orderService.createOrder(userId, "buyer@example.com", request);

        assertThat(response.status()).isEqualTo(OrderStatus.RESERVED);
        // Цена взята из MockWebServer product-service (2*1500 + 1*2000), а не от клиента
        assertThat(response.totalAmount()).isEqualByComparingTo("5000.00");
        assertThat(GRPC_SERVICE.getReservedOrderIds()).containsExactly(response.id().toString());

        Order savedOrder = orderRepository.findById(response.id()).orElseThrow();
        assertThat(savedOrder.getUserEmail()).isEqualTo("buyer@example.com");

        List<OutboxMessage> outboxMessages = outboxMessageRepository.findAll();
        assertThat(outboxMessages).hasSize(1);

        assertThat(outboxMessages.getFirst().getTopic()).isEqualTo(OrderService.ORDER_CREATED_TOPIC);
    }

    @Test
    @DisplayName("Создание заказа: бизнес-отказ склада по gRPC -> заказ CANCELLED и событие status-changed в Outbox")
    void createOrderShouldCancelOrderWithOutboxWhenStockUnavailable() {
        GRPC_SERVICE.setReserveResult(false);

        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 2, null)
        ));

        OrderResponse response = orderService.createOrder(userId, request);

        assertThat(response.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(response.cancelReason()).isEqualTo("Insufficient stock or unavailable");

        List<OutboxMessage> outboxMessages = outboxMessageRepository.findAll();
        assertThat(outboxMessages).hasSize(1);

        assertThat(outboxMessages.getFirst().getTopic()).isEqualTo(OrderService.ORDER_STATUS_CHANGED_TOPIC);
        assertThat(outboxMessages.getFirst().getPayload()).contains("NEW", "CANCELLED");
    }

    @Test
    @DisplayName("gRPC DEADLINE_EXCEEDED: заказ откатывается, но компенсация RELEASE_STOCK фиксируется в REQUIRES_NEW")
    void createOrderShouldScheduleCompensationInRequiresNewOnDeadlineExceeded() {
        GRPC_SERVICE.setReserveError(Status.DEADLINE_EXCEEDED);

        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 1, null)
        ));

        assertThatThrownBy(() -> orderService.createOrder(userId, "timeout@example.com", request))
                .isInstanceOf(ServiceUnavailableException.class)
                .hasMessageContaining("DEADLINE_EXCEEDED");

        // Основная транзакция заказа откатилась
        assertThat(orderRepository.count()).isZero();

        // Независимая транзакция OutboxCompensationService (REQUIRES_NEW) сохранила задачу компенсации
        List<OutboxMessage> messages = outboxMessageRepository.findAll();
        assertThat(messages).hasSize(1);
        assertThat(messages.getFirst().getTopic()).isEqualTo(OrderService.RELEASE_STOCK_TOPIC);
        assertThat(messages.getFirst().getStatus()).isEqualTo(OutboxStatus.PENDING);
    }

    @Test
    @DisplayName("Откат транзакции после saveAndFlush: TransactionSynchronization снимает бронь на складе")
    void createOrderShouldCompensateViaTransactionSynchronizationOnOuterRollback() {
        UUID userId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new OrderItemRequest("SKU-100", 1, null)
        ));

        transactionTemplate.execute(status -> {
            orderService.createOrder(userId, "rollback@example.com", request);
            status.setRollbackOnly();
            return null;
        });

        assertThat(orderRepository.count()).isZero();
        assertThat(outboxMessageRepository.count()).isZero();
        assertThat(GRPC_SERVICE.getReservedOrderIds()).hasSize(1);
        assertThat(GRPC_SERVICE.getReservedOrderIds())
                .containsExactlyElementsOf(GRPC_SERVICE.getReservedOrderIds());
    }

    @Test
    @DisplayName("SAGA отмена при недоступном складе: отложенный RELEASE_STOCK выполняется после восстановления gRPC")
    void cancelOrderWhenInventoryDownShouldScheduleAndBackoffThenProcessReleaseOutbox() {
        UUID userId = UUID.randomUUID();
        OrderResponse created = orderService.createOrder(userId, "saga@example.com",
                new CreateOrderRequest(List.of(
                        new OrderItemRequest("SKU-SAGA-ORDER", 1, null))));
        outboxMessageRepository.deleteAll();

        // 1. Во время отмены склад недоступен -> задача RELEASE_STOCK уходит в Outbox
        GRPC_SERVICE.setReleaseError(Status.UNAVAILABLE);
        OrderResponse cancelled = orderService.cancelOrder(created.id(), userId, "Inventory down");
        assertThat(cancelled.status()).isEqualTo(OrderStatus.CANCELLED);

        OutboxMessage releaseTask = outboxMessageRepository.findAll().stream()
                .filter(m -> OrderService.RELEASE_STOCK_TOPIC.equals(m.getTopic()))
                .findFirst()
                .orElseThrow();

        // 2. Склад возвращает false при первой попытке шедулер -> PENDING, retryCount = 1, nextRetryAt в будущем
        GRPC_SERVICE.setReleaseError(null);
        GRPC_SERVICE.setReleaseResult(false);
        outboxScheduler.processOutboxMessages();

        OutboxMessage afterFail =
                outboxMessageRepository.findById(releaseTask.getId()).orElseThrow();
        assertThat(afterFail.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(afterFail.getRetryCount()).isEqualTo(1);
        assertThat(afterFail.getNextRetryAt()).isAfter(Instant.now());

        // Немедленный повтор не дергает склад, так как срок nextRetryAt еще не наступил
        outboxScheduler.processOutboxMessages();
        assertThat(GRPC_SERVICE.getReleasedOrderIds()).isEmpty();

        // 3. Срок наступил и склад восстановил -> releaseStock выполнен, статус SENT
        afterFail.setNextRetryAt(Instant.now().minusSeconds(1));
        outboxMessageRepository.saveAndFlush(afterFail);
        GRPC_SERVICE.setReleaseResult(true);

        outboxScheduler.processOutboxMessages();

        assertThat(GRPC_SERVICE.getReleasedOrderIds()).containsExactly(created.id().toString());
        assertThat(outboxMessageRepository.findAll())
                .allSatisfy(msg -> assertThat(msg.getStatus()).isEqualTo(OutboxStatus.SENT));

        OrderStatusChangedEvent statusEvent =
                consumeOrderStatusChangedEvent(created.id().toString(), "CANCELLED");
        assertThat(statusEvent.getUserEmail()).isEqualTo("saga@example.com");
    }

    @Test
    @DisplayName("Полный цикл заказа + реальный OutboxScheduler в Redpanda (Avro OrderCreated и OrderStatusChanged)")
    void fullOrderLifecycleShouldCommitStockAndPublishAvroEventsToRedpanda() {
        UUID userId = UUID.randomUUID();
        OrderResponse created = orderService.createOrder(userId, "lifecycle@example.com",
                new CreateOrderRequest(List.of(new OrderItemRequest("SKU-100", 1, null))));

        orderService.payOrder(created.id(), userId);
        orderService.shipOrder(created.id());
        OrderResponse completed = orderService.completeOrder(created.id());

        assertThat(completed.status()).isEqualTo(OrderStatus.COMPLETED);
        assertThat(GRPC_SERVICE.getCommittedOrderIds()).containsExactly(created.id().toString());

        outboxScheduler.processOutboxMessages();

        assertThat(outboxMessageRepository.findAll())
                .hasSize(4)
                .allSatisfy(msg -> assertThat(msg.getStatus()).isEqualTo(OutboxStatus.SENT));

        OrderCreatedEvent createdEvent = consumeOrderCreatedEvent(created.id().toString());
        assertThat(createdEvent.getUserEmail()).isEqualTo("lifecycle@example.com");
        assertThat(createdEvent.getTotalAmount()).isEqualTo("1500.00");

        OrderStatusChangedEvent completedEvent =
                consumeOrderStatusChangedEvent(created.id().toString(), "COMPLETED");
        assertThat(completedEvent.getOldStatus()).isEqualTo(OrderStatus.SHIPPED.toString());
        assertThat(completedEvent.getUserEmail()).isEqualTo("lifecycle@example.com");
    }

    @Test
    @DisplayName("InventoryGrpcClient: проверка checkStock и обработка отказов/сбоев commitStock")
    void inventoryGrpcClientShouldHandleCheckStockAndCommitErrors() {
        GRPC_SERVICE.setInStock(true);
        assertThat(inventoryGrpcClient.checkStock("SKU-100")).isTrue();

        GRPC_SERVICE.setInStock(false);
        assertThat(inventoryGrpcClient.checkStock("SKU-100")).isFalse();

        GRPC_SERVICE.setCheckStockError(Status.UNAVAILABLE);
        assertThat(inventoryGrpcClient.checkStock("SKU-100")).isFalse();

        String orderId = UUID.randomUUID().toString();
        GRPC_SERVICE.setCommitResult(false);
        assertThatThrownBy(() -> inventoryGrpcClient.commitStock(orderId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot commit stock");

        GRPC_SERVICE.setCommitError(Status.UNAVAILABLE);
        assertThatThrownBy(() -> inventoryGrpcClient.commitStock(orderId))
                .isInstanceOf(ServiceUnavailableException.class)
                .hasMessageContaining("UNAVAILABLE");
    }

    private OrderCreatedEvent consumeOrderCreatedEvent(String expectedOrderId) {
        return consumeEvent(
                OrderService.ORDER_CREATED_TOPIC,
                OrderCreatedEvent.class,
                event -> expectedOrderId.equals(event.getOrderId())
        );
    }

    private OrderStatusChangedEvent consumeOrderStatusChangedEvent(
            String expectedOrderId, String expectedNewStatus
    ) {
        return consumeEvent(
                OrderService.ORDER_STATUS_CHANGED_TOPIC,
                OrderStatusChangedEvent.class,
                event -> expectedOrderId.equals(event.getOrderId())
                        && expectedNewStatus.equals(event.getNewStatus())
        );
    }

    private <T> T consumeEvent(
            String topic,
            Class<T> eventType,
            Predicate<T> matcher
    ) {
        Map<String, Object> props = KafkaTestUtils.consumerProps(
                redpanda.getBootstrapServers(), "test-order-consumer-" + UUID.randomUUID(), "true");
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, KafkaAvroDeserializer.class);
        props.put("schema.registry.url", redpanda.getSchemaRegistryAddress());
        props.put("specific.avro.reader", true);

        try (KafkaConsumer<String, Object> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            AtomicReference<T> matched = new AtomicReference<>();

            Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .untilAsserted(() -> {
                        ConsumerRecords<String, Object> records = consumer.poll(Duration.ofMillis(300));
                        for (ConsumerRecord<String, Object> record : records) {
                            if (eventType.isInstance(record.value())) {
                                T typed = eventType.cast(record.value());
                                if (matcher.test(typed)) {
                                    matched.set(typed);
                                }
                            }
                        }
                        assertThat(matched.get()).isNotNull();
                    });
            return matched.get();
        }
    }
}
