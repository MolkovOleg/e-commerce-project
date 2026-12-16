package com.ecommerce.orderservice.service;

import com.ecommerce.orderservice.domain.OutboxMessage;
import com.ecommerce.orderservice.domain.OutboxStatus;
import com.ecommerce.orderservice.repository.OutboxMessageRepository;
import com.ecommerce.orderservice.scheduler.OutboxTraceHelper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Сервис для планирования SAGA-компенсаций в независимой транзакции.
 * Вынесен в отдельный бин, чтобы работал Spring AOP-прокси с Propagation.REQUIRES_NEW:
 * если внешняя транзакция создания заказа откатится (например, при DEADLINE_EXCEEDED или сбое БД),
 * задача на снятие брони всё равно сохранится в outbox_messages.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OutboxCompensationService {

    private final OutboxMessageRepository outboxMessageRepository;
    private final OutboxTraceHelper outboxTraceHelper;

    /**
     * Фиксирует задачу отложенного снятия брони в новой независимой транзакции (REQUIRES_NEW).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void scheduleReleaseStock(String orderId) {
        OutboxMessage message = OutboxMessage.builder()
                .aggregateType(OrderService.AGGREGATE_TYPE_ORDER)
                .aggregateId(orderId)
                .traceparent(outboxTraceHelper.captureTraceparent())
                .topic(OrderService.RELEASE_STOCK_TOPIC)
                .payload("{\"orderId\":\"" + orderId + "\"}")
                .status(OutboxStatus.PENDING)
                .build();

        outboxMessageRepository.save(message);
        log.info("Scheduled RELEASE_STOCK compensation in REQUIRES_NEW transaction for orderId={}", orderId);
    }
}
