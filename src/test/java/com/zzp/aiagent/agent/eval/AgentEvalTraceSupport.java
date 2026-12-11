package com.zzp.aiagent.agent.eval;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

final class AgentEvalTraceSupport implements AutoCloseable {

    private final InMemoryExporter exporter = new InMemoryExporter();
    private final SdkTracerProvider provider = SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(exporter))
            .build();
    private final OtelTracer tracer = new OtelTracer(
            provider.get("agent-eval"),
            new OtelCurrentTraceContext(),
            event -> { });
    private final ObservationRegistry observationRegistry = ObservationRegistry.create();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    AgentEvalTraceSupport() {
        observationRegistry.observationConfig()
                .observationHandler(new DefaultTracingObservationHandler(tracer));
    }

    ObservationRegistry observationRegistry() {
        return observationRegistry;
    }

    SimpleMeterRegistry meterRegistry() {
        return meterRegistry;
    }

    Tracer tracer() {
        return tracer;
    }

    List<TraceSpan> spans(String traceId) {
        return exporter.spans().stream()
                .filter(span -> span.getTraceId().equals(traceId))
                .sorted(Comparator.comparingLong(SpanData::getStartEpochNanos))
                .map(AgentEvalTraceSupport::toTraceSpan)
                .toList();
    }

    private static TraceSpan toTraceSpan(SpanData span) {
        Map<String, Object> attributes = new java.util.TreeMap<>();
        span.getAttributes().asMap().forEach((key, value) ->
                attributes.put(((AttributeKey<?>) key).getKey(), value));
        return new TraceSpan(
                span.getName(), span.getTraceId(), span.getSpanId(),
                span.getParentSpanId(),
                (span.getEndEpochNanos() - span.getStartEpochNanos()) / 1_000_000,
                attributes);
    }

    @Override
    public void close() {
        provider.close();
        meterRegistry.close();
    }

    record TraceSpan(
            String name,
            String traceId,
            String spanId,
            String parentSpanId,
            long durationMs,
            Map<String, Object> attributes
    ) {
        TraceSpan {
            attributes = Map.copyOf(attributes);
        }
    }

    private static final class InMemoryExporter implements SpanExporter {
        private final List<SpanData> spans = new CopyOnWriteArrayList<>();

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            this.spans.addAll(spans);
            return CompletableResultCode.ofSuccess();
        }

        List<SpanData> spans() {
            return new ArrayList<>(spans);
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
