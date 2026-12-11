package com.zzp.aiagent.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.rabbitmq.client.Channel;
import com.zzp.aiagent.core.CorePictureClient;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.image.VisionAnalysisResult;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.service.VisionAnalysisService;
import io.opentelemetry.api.trace.SpanContext;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PictureEventConsumerAndSyncTest {

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Test
    void duplicateEventIsIgnoredAndVisionModelIsCalledOnce() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CorePictureClient core = mock(CorePictureClient.class);
        VisionAnalysisService vision = mock(VisionAnalysisService.class);

        UUID eventId = UUID.randomUUID();
        PictureEventMessage msg = new PictureEventMessage(
                eventId, PictureEventMqConfig.ROUTING_UPLOADED, 100L, 1L, null,
                "PRIVATE", "NOT_SUBMITTED", "PASS", 1L, List.of(), Instant.now());

        // 1st call: not consumed yet (pre-check=0, tx-check=0); 2nd & 3rd calls: consumed (=1)
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM ai.mq_consumed_event"), eq(Integer.class), eq(eventId)))
                .thenReturn(0, 0, 1, 1);
        when(jdbc.queryForObject(contains("SELECT MAX(source_version)"), eq(Long.class), eq(100L)))
                .thenReturn(null);
        when(jdbc.queryForList(contains("SELECT source_version FROM ai.picture_ai_profile"), eq(String.class), eq(100L)))
                .thenReturn(List.of());

        GalleryPicture picture = new GalleryPicture(
                100L, null, null, "sunset", "intro", "nature", List.of("sunset"),
                100L, 10, 10, 1.0, "png", 1L, null, 0, null, "UPLOAD", false,
                LocalDateTime.now(), LocalDateTime.now(), "MAIN", "a".repeat(64),
                "PRIVATE", "NOT_SUBMITTED", "1");
        when(core.getSystemPictureMetadata(100L)).thenReturn(picture);
        when(core.getSystemPictureContent(100L)).thenReturn(new byte[]{1, 2, 3});
        when(vision.analyze(isNull(), anyString(), isNull()))
                .thenReturn(new VisionAnalysisResult("ok", "sun", "beach", "photo", "warm", "wide", "gold", "calm", "prompt"));

        PictureEventSyncService sync = new PictureEventSyncService(jdbc, null, core, vision, null, null, mapper, 30);

        assertThat(sync.processEvent(msg)).isEqualTo(PictureEventSyncService.ProcessOutcome.PROCESSED);
        assertThat(sync.processEvent(msg)).isEqualTo(PictureEventSyncService.ProcessOutcome.DUPLICATE_IGNORED);
        assertThat(sync.processEvent(msg)).isEqualTo(PictureEventSyncService.ProcessOutcome.DUPLICATE_IGNORED);

        verify(vision, times(1)).analyze(isNull(), anyString(), isNull());
        verify(core, times(1)).reportSystemProfileStatus(100L, 1L, "READY", "READY");
    }

    @Test
    void outOfOrderStaleEventIsIgnoredWithoutCallingVision() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CorePictureClient core = mock(CorePictureClient.class);
        VisionAnalysisService vision = mock(VisionAnalysisService.class);

        UUID staleEventId = UUID.randomUUID();
        PictureEventMessage v1Event = new PictureEventMessage(
                staleEventId, PictureEventMqConfig.ROUTING_UPDATED, 200L, 1L, null,
                "PRIVATE", "NOT_SUBMITTED", "PASS", 1L, List.of(), Instant.now());

        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM ai.mq_consumed_event"), eq(Integer.class), eq(staleEventId)))
                .thenReturn(0);
        when(jdbc.queryForObject(contains("SELECT MAX(source_version)"), eq(Long.class), eq(200L)))
                .thenReturn(2L);

        PictureEventSyncService sync = new PictureEventSyncService(jdbc, null, core, vision, null, null, mapper, 30);

        assertThat(sync.processEvent(v1Event)).isEqualTo(PictureEventSyncService.ProcessOutcome.STALE_VERSION_IGNORED);
        verifyNoInteractions(core, vision);
    }

    @Test
    void nonRetryable404SkipsWithoutThrowingRetryable() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CorePictureClient core = mock(CorePictureClient.class);
        VisionAnalysisService vision = mock(VisionAnalysisService.class);

        UUID eventId = UUID.randomUUID();
        PictureEventMessage msg = new PictureEventMessage(
                eventId, PictureEventMqConfig.ROUTING_UPLOADED, 300L, 1L, null,
                "PRIVATE", "NOT_SUBMITTED", "PASS", 1L, List.of(), Instant.now());

        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM ai.mq_consumed_event"), eq(Integer.class), eq(eventId)))
                .thenReturn(0);
        when(jdbc.queryForObject(contains("SELECT MAX(source_version)"), eq(Long.class), eq(300L)))
                .thenReturn(null);
        when(jdbc.queryForList(contains("SELECT source_version FROM ai.picture_ai_profile"), eq(String.class), eq(300L)))
                .thenReturn(List.of());
        when(core.getSystemPictureMetadata(300L))
                .thenThrow(new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));

        PictureEventSyncService sync = new PictureEventSyncService(jdbc, null, core, vision, null, null, mapper, 30);

        assertThat(sync.processEvent(msg)).isEqualTo(PictureEventSyncService.ProcessOutcome.SKIPPED_NON_RETRYABLE);
        verifyNoInteractions(vision);
    }

    @Test
    void consumerRoutesRetry5sThen30sThenDlqAndParsesTraceparent() throws Exception {
        PictureEventSyncService sync = mock(PictureEventSyncService.class);
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        Channel channel = mock(Channel.class);
        PictureEventConsumer consumer = new PictureEventConsumer(mapper, sync, rabbit, 2);

        when(sync.processEvent(any())).thenThrow(new PictureEventSyncService.RetryableEventException("timeout"));

        UUID eventId = UUID.randomUUID();
        PictureEventMessage payload = new PictureEventMessage(
                eventId, PictureEventMqConfig.ROUTING_UPLOADED, 400L, 1L, null,
                "PRIVATE", "NOT_SUBMITTED", "PASS", 1L, List.of(), Instant.now());
        byte[] body = mapper.writeValueAsBytes(payload);
        String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

        SpanContext parsed = PictureEventConsumer.parseTraceparent(traceparent);
        assertThat(parsed).isNotNull();
        assertThat(parsed.isValid()).isTrue();
        assertThat(parsed.getTraceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");

        // Attempt 0 -> 5s retry exchange
        Message m0 = MessageBuilder.withBody(body)
                .setHeader(PictureEventMqConfig.HEADER_EVENT_ID, eventId.toString())
                .setHeader(PictureEventMqConfig.HEADER_ORIGINAL_ROUTING_KEY, PictureEventMqConfig.ROUTING_UPLOADED)
                .setHeader(PictureEventMqConfig.HEADER_TRACEPARENT, traceparent)
                .setHeader(PictureEventMqConfig.HEADER_RETRY_COUNT, 0)
                .build();
        m0.getMessageProperties().setDeliveryTag(1L);
        consumer.handleMessage(PictureEventMqConfig.QUEUE_AI_INDEX, m0, channel);
        verify(rabbit).convertAndSend(eq(PictureEventMqConfig.RETRY_5S_EXCHANGE),
                eq(PictureEventMqConfig.ROUTING_UPLOADED), any(Message.class));

        // Attempt 1 -> 30s retry exchange
        Message m1 = MessageBuilder.withBody(body)
                .setHeader(PictureEventMqConfig.HEADER_ORIGINAL_ROUTING_KEY, PictureEventMqConfig.ROUTING_UPLOADED)
                .setHeader(PictureEventMqConfig.HEADER_RETRY_COUNT, 1)
                .build();
        m1.getMessageProperties().setDeliveryTag(2L);
        consumer.handleMessage(PictureEventMqConfig.QUEUE_AI_INDEX, m1, channel);
        verify(rabbit).convertAndSend(eq(PictureEventMqConfig.RETRY_30S_EXCHANGE),
                eq(PictureEventMqConfig.ROUTING_UPLOADED), any(Message.class));

        // Attempt 2 (exhausted) -> DLQ
        Message m2 = MessageBuilder.withBody(body)
                .setHeader(PictureEventMqConfig.HEADER_ORIGINAL_ROUTING_KEY, PictureEventMqConfig.ROUTING_UPLOADED)
                .setHeader(PictureEventMqConfig.HEADER_RETRY_COUNT, 2)
                .build();
        m2.getMessageProperties().setDeliveryTag(3L);
        consumer.handleMessage(PictureEventMqConfig.QUEUE_AI_INDEX, m2, channel);
        verify(rabbit).convertAndSend(eq(PictureEventMqConfig.DLX_EXCHANGE),
                eq(PictureEventMqConfig.QUEUE_DLQ), any(Message.class));
        verify(channel, times(3)).basicAck(anyLong(), eq(false));
    }
}
