package com.ecommerce.orderservice.scheduler;

import com.ecommerce.common.event.OrderCreatedEvent;
import com.ecommerce.common.event.OrderItemAvro;
import com.ecommerce.common.event.OrderStatusChangedEvent;
import com.ecommerce.orderservice.domain.OutboxMessage;
import com.ecommerce.orderservice.domain.OutboxStatus;
import com.ecommerce.orderservice.dto.outbox.OrderCreatedPayload;
import com.ecommerce.orderservice.dto.outbox.OrderStatusChangedPayload;
import com.ecommerce.orderservice.grpc.InventoryGrpcClient;
import com.ecommerce.orderservice.repository.OutboxMessageRepository;
import com.ecommerce.orderservice.service.OrderService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.avro.specific.SpecificRecord;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxScheduler {

    private static final int BATCH_SIZE = 50;
    private static final long MAX_BACKOFF_SECONDS = 60L;
    private static final int MAX_BACKOFF_SHIFT = 6;

    private final OutboxMessageRepository outboxMessageRepository;
    private final OutboxTraceHelper outboxTraceHelper;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final InventoryGrpcClient inventoryGrpcClient;

    @Scheduled(fixedDelayString = "${outbox.scheduler.fixed-delay:2000}")
    @Transactional
    public void processOutboxMessages() {
        Instant now = Instant.now();
        List<OutboxMessage> pendingMessages = outboxMessageRepository.findPendingForUpdateSkipLocked(
                now,
                BATCH_SIZE
        );

        if (pendingMessages.isEmpty()) {
            return;
        }

        log.info("Found {} pending messages to process", pendingMessages.size());

        for (OutboxMessage message : pendingMessages) {
            outboxTraceHelper.runInParentSpan(
                    message.getTraceparent(),
                    "outbox.process",
                    () -> processSingleMessage(message)
            );
        }
    }

    private void processSingleMessage(OutboxMessage message) {
        try {
            if (OrderService.RELEASE_STOCK_TOPIC.equals(message.getTopic())) {
                // Внутренняя SAGA-компенсация: выполняем отложенное снятие брони через gRPC вместо Kafka,
                // при false бросаем исключение, чтобы Outbox оставил задачу в PENDING для повторной попытки
                boolean released = inventoryGrpcClient.releaseStock(message.getAggregateId());
                if (!released) {
                    throw new IllegalStateException(
                            "Inventory service failed to release stock for orderId=" +
                                    message.getAggregateId());
                }
            } else {
                SpecificRecord avroRecord = buildAvroRecord(message);

                // Синхронно ждем подтверждение от брокера Kafka перед сменой статуса на SENT
                kafkaTemplate.send(message.getTopic(), message.getAggregateId(), avroRecord)
                        .get(5, TimeUnit.SECONDS);
            }

            message.setStatus(OutboxStatus.SENT);
            message.setProcessedAt(Instant.now());
            message.setErrorMessage(null);

            log.info("Successfully published outbox message id={}, topic={} aggregateId={}",
                    message.getId(), message.getTopic(), message.getAggregateId());
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }

            outboxTraceHelper.markCurrentSpanError(ex);
            String errorText = ex.getMessage() != null
                    ? ex.getMessage()
                    : ex.getClass().getSimpleName();
            message.setErrorMessage(errorText);

            if (ex instanceof JsonProcessingException || ex instanceof IllegalArgumentException) {
                // Несовместимая ошибка контракта/формата: переводим в FAILED, чтобы не блокировать очередь PENDING
                message.setStatus(OutboxStatus.FAILED);
                message.setProcessedAt(Instant.now());
                log.error("Non-retryable outbox error for message id={}, marking FAILED: {}",
                        message.getId(), errorText);
            } else {
                int nextRetry = message.getRetryCount() + 1;
                long backoffSeconds = calculateBackoffSeconds(nextRetry);

                // Не переводим в вечный FAILED: оставляем PENDING с экспоненциальным бэкоффом до 60с
                message.setRetryCount(nextRetry);
                message.setStatus(OutboxStatus.PENDING);
                message.setNextRetryAt(Instant.now().plusSeconds(backoffSeconds));
                log.warn("Failed to process outbox message id={} (retry #{}), next retry in {}s: {}",
                        message.getId(), nextRetry, backoffSeconds, message.getErrorMessage());
            }
        }
        outboxMessageRepository.save(message);
    }

    /**
     * Расчет экспоненциального бэкоффа
     */
    long calculateBackoffSeconds(int retryCount) {
        int shift = Math.clamp(retryCount, 1, MAX_BACKOFF_SHIFT);
        return Math.min(MAX_BACKOFF_SECONDS, 1L << shift);
    }

    private SpecificRecord buildAvroRecord(OutboxMessage message) throws Exception {
        return switch (message.getTopic()) {
            case OrderService.ORDER_CREATED_TOPIC -> {
                OrderCreatedPayload payload = objectMapper.readValue(
                        message.getPayload(),
                        OrderCreatedPayload.class
                );

                List<OrderItemAvro> avroItems = payload.items().stream()
                        .map(item -> OrderItemAvro.newBuilder()
                                .setStockId(item.stockId())
                                .setQuantity(item.quantity())
                                .setPrice(item.price().toPlainString())
                                .build())
                        .toList();

                yield OrderCreatedEvent.newBuilder()
                        .setEventId(payload.eventId().toString())
                        .setOrderId(payload.orderId().toString())
                        .setUserId(payload.userId().toString())
                        .setUserEmail(payload.userEmail() != null ? payload.userEmail() : "")
                        .setTotalAmount(payload.totalAmount().toPlainString())
                        .setItems(avroItems)
                        .setStatus(payload.status())
                        .setCreatedAt(payload.createdAt())
                        .build();
            }
            case OrderService.ORDER_STATUS_CHANGED_TOPIC -> {
                OrderStatusChangedPayload payload = objectMapper.readValue(
                        message.getPayload(),
                        OrderStatusChangedPayload.class
                );

                yield OrderStatusChangedEvent.newBuilder()
                        .setEventId(payload.eventId().toString())
                        .setOrderId(payload.orderId().toString())
                        .setUserId(payload.userId().toString())
                        .setUserEmail(payload.userEmail() != null ? payload.userEmail() : "")
                        .setOldStatus(payload.oldStatus())
                        .setNewStatus(payload.newStatus())
                        .setReason(payload.reason())
                        .setUpdatedAt(payload.updatedAt())
                        .build();
            }
            default -> throw new IllegalArgumentException("Unsupported outbox topic " + message.getTopic());
        };
    }
}
