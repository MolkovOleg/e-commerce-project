package com.ecommerce.orderservice.scheduler;

import com.ecommerce.orderservice.domain.OrderStatus;
import com.ecommerce.orderservice.domain.OutboxMessage;
import com.ecommerce.orderservice.domain.OutboxStatus;
import com.ecommerce.orderservice.dto.outbox.OrderStatusChangedPayload;
import com.ecommerce.orderservice.grpc.InventoryGrpcClient;
import com.ecommerce.orderservice.repository.OutboxMessageRepository;
import com.ecommerce.orderservice.service.OrderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OutboxSchedulerTest {

    @Mock
    private OutboxMessageRepository outboxMessageRepository;

    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;

    @Mock
    private InventoryGrpcClient inventoryGrpcClient;

    private ObjectMapper objectMapper;
    private OutboxScheduler outboxScheduler;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        outboxScheduler = new OutboxScheduler(
                outboxMessageRepository,
                new OutboxTraceHelper(Tracer.NOOP, Propagator.NOOP),
                kafkaTemplate,
                objectMapper,
                inventoryGrpcClient
        );
    }

    @Test
    @DisplayName("При сбое Kafka сообщение остаётся PENDING, растёт retryCount и ставится nextRetryAt по backoff")
    void processOutboxShouldKeepPendingAndScheduleBackoffWhenKafkaFails() throws Exception {
        UUID orderId = UUID.randomUUID();
        OrderStatusChangedPayload payload = OrderStatusChangedPayload.builder()
                .eventId(UUID.randomUUID())
                .orderId(orderId)
                .userId(UUID.randomUUID())
                .oldStatus(OrderStatus.RESERVED.name())
                .newStatus(OrderStatus.PAID.name())
                .reason("Order paid")
                .updatedAt(Instant.now())
                .build();

        Instant before = Instant.now();
        OutboxMessage message = OutboxMessage.builder()
                .id(UUID.randomUUID())
                .aggregateType(OrderService.AGGREGATE_TYPE_ORDER)
                .aggregateId(orderId.toString())
                .topic(OrderService.ORDER_STATUS_CHANGED_TOPIC)
                .payload(objectMapper.writeValueAsString(payload))
                .status(OutboxStatus.PENDING)
                .retryCount(5)
                .nextRetryAt(before.minusSeconds(1))
                .build();
        when(outboxMessageRepository.findPendingForUpdateSkipLocked(any(Instant.class), anyInt()))
                .thenReturn(List.of(message));
        when(kafkaTemplate.send(anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Kafka unavailable")));

        outboxScheduler.processOutboxMessages();

        // После 6-й попытки сообщение НЕ уходит в FAILED, а ждет 60 сек (потолок бэкофф)
        assertThat(message.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(message.getRetryCount()).isEqualTo(6);
        assertThat(message.getNextRetryAt()).isAfterOrEqualTo(before.plusSeconds(59));
        assertThat(message.getErrorMessage()).contains("Kafka unavailable");
        verify(outboxMessageRepository).save(any(OutboxMessage.class));
    }

    @Test
    @DisplayName("Расчёт экспоненциального бэкоффа: 2с, 4с, 8с, 16с, 32с, потолок 60с без переполнения")
    void calculateBackoffSecondsShouldGrowExponentiallyWithCap() {
        assertThat(outboxScheduler.calculateBackoffSeconds(1)).isEqualTo(2L);
        assertThat(outboxScheduler.calculateBackoffSeconds(2)).isEqualTo(4L);
        assertThat(outboxScheduler.calculateBackoffSeconds(3)).isEqualTo(8L);
        assertThat(outboxScheduler.calculateBackoffSeconds(4)).isEqualTo(16L);
        assertThat(outboxScheduler.calculateBackoffSeconds(5)).isEqualTo(32L);
        assertThat(outboxScheduler.calculateBackoffSeconds(6)).isEqualTo(60L);
        assertThat(outboxScheduler.calculateBackoffSeconds(100)).isEqualTo(60L);
    }

    @Test
    @DisplayName("Неподдерживаемый топик (IllegalArgumentException) сразу переводит сообщение в FAILED")
    void processOutboxShouldMarkFailedWhenTopicUnsupported() {
        OutboxMessage message = OutboxMessage.builder()
                .id(UUID.randomUUID())
                .aggregateType(OrderService.AGGREGATE_TYPE_ORDER)
                .aggregateId(UUID.randomUUID().toString())
                .topic("unknown.topic")
                .payload("{}")
                .status(OutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(Instant.now().minusSeconds(1))
                .build();

        when(outboxMessageRepository.findPendingForUpdateSkipLocked(any(Instant.class), anyInt()))
                .thenReturn(List.of(message));

        outboxScheduler.processOutboxMessages();

        assertThat(message.getStatus()).isEqualTo(OutboxStatus.FAILED);
        assertThat(message.getProcessedAt()).isNotNull();
        assertThat(message.getRetryCount()).isZero();
        assertThat(message.getErrorMessage()).contains("Unsupported outbox topic");
        verify(outboxMessageRepository).save(message);
    }

    @Test
    @DisplayName("Битый JSON payload (JsonProcessingException) сразу переводит сообщение в FAILED")
    void processOutboxShouldMarkFailedWhenPayloadInvalidJson() {
        OutboxMessage message = OutboxMessage.builder()
                .id(UUID.randomUUID())
                .aggregateType(OrderService.AGGREGATE_TYPE_ORDER)
                .aggregateId(UUID.randomUUID().toString())
                .topic(OrderService.ORDER_STATUS_CHANGED_TOPIC)
                .payload("{not-valid-json")
                .status(OutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(Instant.now().minusSeconds(1))
                .build();

        when(outboxMessageRepository.findPendingForUpdateSkipLocked(any(Instant.class), anyInt()))
                .thenReturn(List.of(message));

        outboxScheduler.processOutboxMessages();

        assertThat(message.getStatus()).isEqualTo(OutboxStatus.FAILED);
        assertThat(message.getProcessedAt()).isNotNull();
        assertThat(message.getRetryCount()).isZero();
        assertThat(message.getErrorMessage()).isNotBlank();
        verify(outboxMessageRepository).save(message);
    }
}
