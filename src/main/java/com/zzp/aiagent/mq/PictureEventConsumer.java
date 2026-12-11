package com.zzp.aiagent.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;

import static com.zzp.aiagent.mq.PictureEventMqConfig.*;

/**
 * RabbitMQ consumer for picture lifecycle events in {@code ai-agent}.
 *
 * <p>Implements manual ACK, W3C {@code traceparent} OpenTelemetry Span Links, exponential TTL
 * retry queues (5s -> 30s), and dead-letter routing after retry exhaustion.</p>
 */
@Component
@ConditionalOnProperty(prefix = "app.mq", name = "enabled", havingValue = "true")
@Slf4j
public class PictureEventConsumer {

    private final ObjectMapper objectMapper;
    private final PictureEventSyncService syncService;
    private final RabbitTemplate rabbitTemplate;
    private final int maxRetryCount;

    public PictureEventConsumer(ObjectMapper objectMapper,
                                PictureEventSyncService syncService,
                                RabbitTemplate rabbitTemplate,
                                @Value("${app.mq.max-retry-count:2}") int maxRetryCount) {
        this.objectMapper = objectMapper;
        this.syncService = syncService;
        this.rabbitTemplate = rabbitTemplate;
        this.maxRetryCount = Math.max(0, maxRetryCount);
    }

    @RabbitListener(queues = QUEUE_AI_INDEX, ackMode = "MANUAL")
    public void onIndexEvent(Message message, Channel channel) throws IOException {
        handleMessage(QUEUE_AI_INDEX, message, channel);
    }

    @RabbitListener(queues = QUEUE_AI_METADATA, ackMode = "MANUAL")
    public void onMetadataEvent(Message message, Channel channel) throws IOException {
        handleMessage(QUEUE_AI_METADATA, message, channel);
    }

    void handleMessage(String queueName, Message message, Channel channel) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        String traceparent = headerAsString(message, HEADER_TRACEPARENT);
        int retryCount = headerAsInt(message, HEADER_RETRY_COUNT, 0);

        Span span = startConsumerSpan(queueName, traceparent, retryCount);
        try (Scope ignored = span.makeCurrent()) {
            PictureEventMessage payload;
            try {
                payload = objectMapper.readValue(message.getBody(), PictureEventMessage.class);
            } catch (Exception parseError) {
                log.warn("[PictureEventMQ] invalid JSON in queue={}, acking non-retryably: {}",
                        queueName, parseError.getMessage());
                span.setStatus(StatusCode.ERROR, "malformed_json");
                channel.basicAck(deliveryTag, false);
                return;
            }
            if (payload.eventId() != null) {
                span.setAttribute("messaging.message.id", payload.eventId().toString());
            }
            if (payload.pictureId() != null) {
                span.setAttribute("picture.id", payload.pictureId());
            }
            if (payload.eventType() != null) {
                span.setAttribute("picture.event.type", payload.eventType());
            }

            PictureEventSyncService.ProcessOutcome outcome = syncService.processEvent(payload);
            span.setAttribute("picture.event.outcome", outcome.name());
            channel.basicAck(deliveryTag, false);
        } catch (PictureEventSyncService.RetryableEventException retryable) {
            span.recordException(retryable);
            span.setStatus(StatusCode.ERROR, retryable.getMessage());
            routeToRetryOrDlq(message, retryCount, retryable.getMessage());
            channel.basicAck(deliveryTag, false);
        } catch (Exception unexpected) {
            span.recordException(unexpected);
            span.setStatus(StatusCode.ERROR, unexpected.getMessage());
            routeToRetryOrDlq(message, retryCount, unexpected.getClass().getSimpleName() + ": " + unexpected.getMessage());
            channel.basicAck(deliveryTag, false);
        } finally {
            span.end();
        }
    }

    private void routeToRetryOrDlq(Message original, int currentRetryCount, String errorMessage) {
        String originalRoutingKey = headerAsString(original, HEADER_ORIGINAL_ROUTING_KEY);
        if (originalRoutingKey == null || originalRoutingKey.isBlank()) {
            originalRoutingKey = original.getMessageProperties().getReceivedRoutingKey();
        }
        String eventId = headerAsString(original, HEADER_EVENT_ID);
        String eventType = headerAsString(original, HEADER_EVENT_TYPE);
        String traceparent = headerAsString(original, HEADER_TRACEPARENT);
        String truncatedError = errorMessage == null ? "unknown"
                : errorMessage.substring(0, Math.min(errorMessage.length(), 500));

        var builder = MessageBuilder
                .withBody(original.getBody())
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setHeader(HEADER_RETRY_COUNT, currentRetryCount + 1)
                .setHeader(HEADER_LAST_ERROR, truncatedError);
        if (eventId != null) builder.setHeader(HEADER_EVENT_ID, eventId).setMessageId(eventId);
        if (eventType != null) builder.setHeader(HEADER_EVENT_TYPE, eventType);
        if (originalRoutingKey != null) builder.setHeader(HEADER_ORIGINAL_ROUTING_KEY, originalRoutingKey);
        if (traceparent != null) builder.setHeader(HEADER_TRACEPARENT, traceparent);

        if (currentRetryCount < maxRetryCount) {
            String retryExchange = currentRetryCount == 0 ? RETRY_5S_EXCHANGE : RETRY_30S_EXCHANGE;
            String routingKey = (originalRoutingKey == null || originalRoutingKey.isBlank())
                    ? ROUTING_UPLOADED : originalRoutingKey;
            // Publish to dedicated TTL retry exchange preserving the exact original routing key,
            // so upon TTL expiration RabbitMQ dead-letters back to picture.events.exchange with
            // the original routing key intact.
            rabbitTemplate.convertAndSend(retryExchange, routingKey, builder.build());
            log.warn("[PictureEventMQ] retry #{} scheduled via {} eventId={} routingKey={} error={}",
                    currentRetryCount + 1, retryExchange, eventId, routingKey, truncatedError);
        } else {
            rabbitTemplate.convertAndSend(DLX_EXCHANGE, QUEUE_DLQ, builder.build());
            log.error("[PictureEventMQ] retries exhausted ({}), routed to DLQ eventId={} routingKey={} error={}",
                    currentRetryCount + 1, eventId, originalRoutingKey, truncatedError);
        }
    }

    static Span startConsumerSpan(String queueName, String traceparent, int retryCount) {
        Tracer tracer = GlobalOpenTelemetry.getTracer("com.zzp.aiagent.mq");
        SpanBuilder builder = tracer.spanBuilder("mq.consume " + queueName)
                .setSpanKind(SpanKind.CONSUMER)
                .setAttribute("messaging.system", "rabbitmq")
                .setAttribute("messaging.destination.name", queueName)
                .setAttribute("messaging.rabbitmq.retry_count", retryCount);
        SpanContext upstream = parseTraceparent(traceparent);
        if (upstream != null && upstream.isValid()) {
            builder.addLink(upstream);
        }
        return builder.startSpan();
    }

    static SpanContext parseTraceparent(String traceparent) {
        if (traceparent == null || traceparent.isBlank()) {
            return null;
        }
        String[] parts = traceparent.trim().split("-");
        if (parts.length != 4 || parts[1].length() != 32 || parts[2].length() != 16) {
            return null;
        }
        try {
            TraceFlags flags = "01".equals(parts[3]) ? TraceFlags.getSampled() : TraceFlags.getDefault();
            return SpanContext.createFromRemoteParent(parts[1], parts[2], flags, TraceState.getDefault());
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static String headerAsString(Message message, String header) {
        Object val = message.getMessageProperties().getHeader(header);
        return val == null ? null : val.toString();
    }

    private static int headerAsInt(Message message, String header, int fallback) {
        Object val = message.getMessageProperties().getHeader(header);
        if (val instanceof Number n) return n.intValue();
        if (val instanceof String s) {
            try { return Integer.parseInt(s); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }
}
