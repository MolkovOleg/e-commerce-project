package com.ecommerce.orderservice.scheduler;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OutboxTraceHelperTest {

    private static final String SAMPLE_TRACEPARENT =
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    @Mock
    Span.Builder spanBuilder;
    @Mock
    TraceContext traceContext;
    @Mock
    Tracer.SpanInScope spanInScope;
    @Mock
    private Tracer tracer;
    @Mock
    private Propagator propagator;
    @Mock
    private Span span;

    private OutboxTraceHelper outboxTraceHelper;

    @BeforeEach
    void setUp() {
        outboxTraceHelper = new OutboxTraceHelper(tracer, propagator);
    }

    @Test
    @DisplayName("captureTraceparent возвращает null, если в потоке нет активного спана")
    void captureTraceparentShouldReturnNullWhenNoActiveSpan() {
        when(tracer.currentSpan()).thenReturn(null);

        String result = outboxTraceHelper.captureTraceparent();
        assertThat(result).isNull();
        verifyNoInteractions(propagator);
    }

    @Test
    @DisplayName("captureTraceparent извлекает заголовок traceparent через Propagator из активного спана")
    void captureTraceparentShouldInjectTraceparentFromCurrentSpan() {
        when(tracer.currentSpan()).thenReturn(span);
        when(span.context()).thenReturn(traceContext);

        doAnswer(invocation -> {
            Map<String, String> carrier = invocation.getArgument(1);
            Propagator.Setter<Map<String, String>> setter = invocation.getArgument(2);
            setter.set(carrier, "traceparent", SAMPLE_TRACEPARENT);
            return null;
        }).when(propagator).inject(eq(traceContext), any(), any());

        String result = outboxTraceHelper.captureTraceparent();

        assertThat(result).isEqualTo(SAMPLE_TRACEPARENT);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    @DisplayName("runInParentSpan выполняет action без создания спана, если traceparent пустой")
    void runInParentSpanShouldExecuteDirectlyWhenTraceparentBlank(String traceparent) {
        AtomicBoolean executed = new AtomicBoolean(false);

        outboxTraceHelper.runInParentSpan(traceparent, "outbox.process", () -> executed.set(true));

        assertThat(executed.get()).isTrue();
        verifyNoInteractions(propagator, tracer);
    }

    @Test
    @DisplayName("runInParentSpan восстанавливает родительский спан, активирует scope и закрывает спан")
    void runInParentSpanShouldRestoreParentSpanAndCloseResourcesInOrder() {
        AtomicReference<String> extractedValue = new AtomicReference<>();
        AtomicBoolean executed = new AtomicBoolean(false);

        when(propagator.extract(any(), any())).thenAnswer(invocation -> {
            Map<String, String> carrier = invocation.getArgument(0);
            Propagator.Getter<Map<String, String>> getter = invocation.getArgument(1);
            extractedValue.set(getter.get(carrier, "traceparent"));
            return spanBuilder;
        });
        when(spanBuilder.name("outbox.process")).thenReturn(spanBuilder);
        when(spanBuilder.kind(Span.Kind.PRODUCER)).thenReturn(spanBuilder);
        when(spanBuilder.start()).thenReturn(span);
        when(tracer.withSpan(span)).thenReturn(spanInScope);

        outboxTraceHelper.runInParentSpan(
                SAMPLE_TRACEPARENT, "outbox.process", () -> executed.set(true));

        assertThat(extractedValue.get()).isEqualTo(SAMPLE_TRACEPARENT);
        assertThat(executed).isTrue();

        InOrder inOrder = inOrder(spanBuilder, tracer, spanInScope, span);
        inOrder.verify(spanBuilder).name("outbox.process");
        inOrder.verify(spanBuilder).kind(Span.Kind.PRODUCER);
        inOrder.verify(spanBuilder).start();
        inOrder.verify(tracer).withSpan(span);
        inOrder.verify(spanInScope).close();
        inOrder.verify(span).end();
        verify(span, never()).error(any());
    }

    @Test
    @DisplayName("runInParentSpan помечает ошибку на спане и всё равно закрывает span.end() при исключении")
    void runInParentSpanShouldRecordErrorAndEndSpanOnRuntimeException() {
        RuntimeException failure = new IllegalStateException("Kafka unavailable");

        when(propagator.extract(any(), any())).thenReturn(spanBuilder);
        when(spanBuilder.name("outbox.process")).thenReturn(spanBuilder);
        when(spanBuilder.kind(Span.Kind.PRODUCER)).thenReturn(spanBuilder);
        when(spanBuilder.start()).thenReturn(span);
        when(tracer.withSpan(span)).thenReturn(spanInScope);

        assertThatThrownBy(() -> outboxTraceHelper.runInParentSpan(
                SAMPLE_TRACEPARENT,
                "outbox.process",
                () -> {
                    throw failure;
                }
        )).isSameAs(failure);

        verify(span).error(failure);
        verify(spanInScope).close();
        verify(span).end();
    }
}
