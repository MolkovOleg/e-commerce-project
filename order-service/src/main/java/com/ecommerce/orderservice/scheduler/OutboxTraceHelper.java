package com.ecommerce.orderservice.scheduler;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.Map;

@Component
@RequiredArgsConstructor
public class OutboxTraceHelper {

    private static final String TRACEPARENT_HEADER = "traceparent";

    private final Tracer tracer;
    private final Propagator propagator;

    /**
     * Извлекает W3C traceparent из текущего активного спана для сохранения в outbox_messages
     */
    public String captureTraceparent() {
        Span currentSpan = tracer.currentSpan();
        if (currentSpan == null) {
            return null;
        }

        Map<String, String> carrier = new HashMap<>();
        propagator.inject(currentSpan.context(), carrier, Map::put);
        return carrier.get(TRACEPARENT_HEADER);
    }

    /**
     * Восстанавливает родительский трейс из tracparent (если задан),
     * запускает дочерний спан на время выполненния action и гарантировано закрывает его
     */
    public void runInParentSpan(String traceparent, String spanName, Runnable action) {
        if (!StringUtils.hasText(traceparent)) {
            action.run();
            return;
        }

        Map<String, String> carrier = Map.of(TRACEPARENT_HEADER, traceparent);
        Span span = propagator.extract(carrier, Map::get)
                .name(spanName)
                .kind(Span.Kind.PRODUCER)
                .start();

        try (Tracer.SpanInScope scope = tracer.withSpan(span)) {
            action.run();
        } catch (RuntimeException ex) {
            span.error(ex);
            throw ex;
        } finally {
            span.end();
        }
    }

    /**
     * Помечает текущий спан ошибкой без прерывания пакетной обработки
     */
    public void markCurrentSpanError(Throwable ex) {
        Span currentSpan = tracer.currentSpan();
        if (currentSpan != null) {
            currentSpan.error(ex);
        }
    }
}
