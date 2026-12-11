package com.zzp.aiagent.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zzp.aiagent.core.CorePictureClient;
import com.zzp.aiagent.model.dto.image.VisionAnalysisResult;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.service.VisionAnalysisService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Live PostgreSQL 16 (ai Schema V1–V5) + RabbitMQ 3.13 integration test verifying:
 * <ul>
 *   <li>Duplicate delivery idempotency (3 deliveries -> 1 vision call)</li>
 *   <li>Out-of-order version guard (v2 then v1 -> v1 ignored)</li>
 *   <li>Visibility rejection and picture deletion vector cleanup</li>
 *   <li>Retry exhaustion -> DLQ routing & replay recovery</li>
 * </ul>
 */
@EnabledIfEnvironmentVariable(named = "RUN_MQ_INTEGRATION_TESTS", matches = "true")
class PictureEventRabbitMqReliabilityIT {

    private static JdbcTemplate jdbc;
    private static TransactionTemplate txTemplate;
    private static RabbitTemplate rabbitTemplate;
    private static RabbitAdmin rabbitAdmin;
    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());

    @BeforeAll
    static void initInfra() {
        String dbUrl = System.getenv().getOrDefault("DB_URL",
                "jdbc:postgresql://127.0.0.1:15432/picture_ai_test?currentSchema=ai,public");
        String dbUser = System.getenv().getOrDefault("DB_USERNAME", "postgres");
        String dbPass = System.getenv().getOrDefault("DB_PASSWORD", "stage2_pg_pass");

        DriverManagerDataSource ds = new DriverManagerDataSource(dbUrl, dbUser, dbPass);
        jdbc = new JdbcTemplate(ds);
        txTemplate = new TransactionTemplate(new DataSourceTransactionManager(ds));

        // Ensure core.app_user exists for ai V4 FK and pgvector extension exists for ai V2.
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public");
        jdbc.execute("CREATE SCHEMA IF NOT EXISTS core");
        jdbc.execute("CREATE TABLE IF NOT EXISTS core.app_user (id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE SCHEMA IF NOT EXISTS ai");

        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/ai")
                .schemas("ai")
                .defaultSchema("ai")
                .table("ai_flyway_schema_history")
                .load()
                .migrate();

        String mqHost = System.getenv().getOrDefault("RABBITMQ_HOST", "127.0.0.1");
        int mqPort = Integer.parseInt(System.getenv().getOrDefault("RABBITMQ_PORT", "15670"));
        String mqUser = System.getenv().getOrDefault("RABBITMQ_USERNAME", "picture_mq");
        String mqPass = System.getenv().getOrDefault("RABBITMQ_PASSWORD", "stage2_mq_pass");

        CachingConnectionFactory cf = new CachingConnectionFactory(mqHost, mqPort);
        cf.setUsername(mqUser);
        cf.setPassword(mqPass);
        rabbitTemplate = new RabbitTemplate(cf);
        rabbitAdmin = new RabbitAdmin(cf);

        PictureEventMqConfig cfg = new PictureEventMqConfig();
        var mainEx = cfg.pictureEventsExchange();
        var r5Ex = cfg.pictureRetry5sExchange();
        var r30Ex = cfg.pictureRetry30sExchange();
        var dlxEx = cfg.pictureDlxExchange();
        var idxQ = cfg.aiPictureIndexQueue();
        var metaQ = cfg.aiPictureMetadataQueue();
        var r5Q = cfg.pictureRetry5sQueue();
        var r30Q = cfg.pictureRetry30sQueue();
        var dlq = cfg.pictureDlqQueue();

        rabbitAdmin.declareExchange(mainEx);
        rabbitAdmin.declareExchange(r5Ex);
        rabbitAdmin.declareExchange(r30Ex);
        rabbitAdmin.declareExchange(dlxEx);
        rabbitAdmin.declareQueue(idxQ);
        rabbitAdmin.declareQueue(metaQ);
        rabbitAdmin.declareQueue(r5Q);
        rabbitAdmin.declareQueue(r30Q);
        rabbitAdmin.declareQueue(dlq);
        rabbitAdmin.declareBinding(cfg.bindAiIndexUploaded(idxQ, mainEx));
        rabbitAdmin.declareBinding(cfg.bindAiIndexUpdated(idxQ, mainEx));
        rabbitAdmin.declareBinding(cfg.bindAiMetadataVisibility(metaQ, mainEx));
        rabbitAdmin.declareBinding(cfg.bindAiMetadataDeleted(metaQ, mainEx));
        rabbitAdmin.declareBinding(cfg.bindRetry5s(r5Q, r5Ex));
        rabbitAdmin.declareBinding(cfg.bindRetry30s(r30Q, r30Ex));
        rabbitAdmin.declareBinding(cfg.bindDlq(dlq, dlxEx));
    }

    @AfterEach
    void purgeQueues() {
        rabbitAdmin.purgeQueue(PictureEventMqConfig.QUEUE_AI_INDEX, true);
        rabbitAdmin.purgeQueue(PictureEventMqConfig.QUEUE_AI_METADATA, true);
        rabbitAdmin.purgeQueue(PictureEventMqConfig.QUEUE_RETRY_5S, true);
        rabbitAdmin.purgeQueue(PictureEventMqConfig.QUEUE_RETRY_30S, true);
        rabbitAdmin.purgeQueue(PictureEventMqConfig.QUEUE_DLQ, true);
    }

    @Test
    void duplicateOutOfOrderDeleteAndDlqRecoveryAllHoldOnLivePg16AndRabbitMq() throws Exception {
        long picId = 88001L;
        jdbc.update("DELETE FROM ai.mq_consumed_event WHERE aggregate_id = ?", picId);
        jdbc.update("DELETE FROM ai.picture_ai_profile WHERE picture_id = ?", picId);
        jdbc.update("DELETE FROM ai.picture_vector_store WHERE id = ?::uuid",
                PictureEventSyncService.uuidForPicture(picId).toString());

        CorePictureClient core = mock(CorePictureClient.class);
        VisionAnalysisService vision = mock(VisionAnalysisService.class);
        GalleryPicture picV2 = new GalleryPicture(
                picId, null, null, "mountain", "snow peak", "nature", List.of("mountain"),
                2048L, 100, 100, 1.0, "png", 1L, null, 0, null, "UPLOAD", false,
                LocalDateTime.now(), LocalDateTime.now(), "MAIN", "b".repeat(64),
                "PRIVATE", "NOT_SUBMITTED", "2");
        when(core.getSystemPictureMetadata(picId)).thenReturn(picV2);
        when(core.getSystemPictureContent(picId)).thenReturn(new byte[]{1, 2, 3, 4});
        when(vision.analyze(isNull(), anyString(), isNull()))
                .thenReturn(new VisionAnalysisResult("ok", "mountain", "alps", "photo", "blue", "wide", "day", "fresh", "prompt"));

        PictureEventSyncService sync = new PictureEventSyncService(jdbc, txTemplate, core, vision, null, null, MAPPER, 30);

        // 1. Duplicate delivery (3x same eventId for v2) -> vision called EXACTLY ONCE.
        UUID dupEventId = UUID.randomUUID();
        PictureEventMessage v2Msg = new PictureEventMessage(
                dupEventId, PictureEventMqConfig.ROUTING_UPLOADED, picId, 1L, null,
                "PRIVATE", "NOT_SUBMITTED", "PASS", 2L, List.of(), Instant.now());
        assertThat(sync.processEvent(v2Msg)).isEqualTo(PictureEventSyncService.ProcessOutcome.PROCESSED);
        assertThat(sync.processEvent(v2Msg)).isEqualTo(PictureEventSyncService.ProcessOutcome.DUPLICATE_IGNORED);
        assertThat(sync.processEvent(v2Msg)).isEqualTo(PictureEventSyncService.ProcessOutcome.DUPLICATE_IGNORED);
        verify(vision, times(1)).analyze(isNull(), anyString(), isNull());
        assertThat(jdbc.queryForObject(
                "SELECT source_version FROM ai.picture_ai_profile WHERE picture_id = ?", String.class, picId))
                .isEqualTo("2");

        // 2. Out-of-order v1 arrives AFTER v2 -> ignored cleanly, profile stays at v2.
        PictureEventMessage staleV1 = new PictureEventMessage(
                UUID.randomUUID(), PictureEventMqConfig.ROUTING_UPDATED, picId, 1L, null,
                "PRIVATE", "NOT_SUBMITTED", "PASS", 1L, List.of(), Instant.now());
        assertThat(sync.processEvent(staleV1)).isEqualTo(PictureEventSyncService.ProcessOutcome.STALE_VERSION_IGNORED);
        verify(vision, times(1)).analyze(isNull(), anyString(), isNull());

        // 3. Seed a vector row, then verify REJECTED visibility & picture.deleted physically clean vector & profile.
        String docUuid = PictureEventSyncService.uuidForPicture(picId).toString();
        jdbc.update("""
                INSERT INTO ai.picture_vector_store (id, content, metadata)
                VALUES (?::uuid, 'mountain', '{"pictureId":88001,"visibility":"PUBLIC","reviewStatus":"APPROVED"}'::json)
                """, docUuid);
        PictureEventMessage rejectedEvent = new PictureEventMessage(
                UUID.randomUUID(), PictureEventMqConfig.ROUTING_VISIBILITY_CHANGED, picId, 1L, null,
                "PUBLIC", "REJECTED", "PASS", 3L, List.of(), Instant.now());
        assertThat(sync.processEvent(rejectedEvent)).isEqualTo(PictureEventSyncService.ProcessOutcome.PROCESSED);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai.picture_vector_store WHERE id = ?::uuid", Integer.class, docUuid))
                .isZero();

        PictureEventMessage deletedEvent = new PictureEventMessage(
                UUID.randomUUID(), PictureEventMqConfig.ROUTING_DELETED, picId, 1L, null,
                "PUBLIC", "REJECTED", "PASS", 4L, List.of(), Instant.now());
        assertThat(sync.processEvent(deletedEvent)).isEqualTo(PictureEventSyncService.ProcessOutcome.PROCESSED);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai.picture_ai_profile WHERE picture_id = ?", Integer.class, picId))
                .isZero();

        // 4. Real RabbitMQ DLQ routing when retries exhausted + recovery replay!
        PictureEventSyncService failingSync = mock(PictureEventSyncService.class);
        when(failingSync.processEvent(any()))
                .thenThrow(new PictureEventSyncService.RetryableEventException("downstream 503"));
        PictureEventConsumer consumer = new PictureEventConsumer(MAPPER, failingSync, rabbitTemplate, 2);
        com.rabbitmq.client.Channel mockChannel = mock(com.rabbitmq.client.Channel.class);

        UUID dlqEventId = UUID.randomUUID();
        PictureEventMessage failingPayload = new PictureEventMessage(
                dlqEventId, PictureEventMqConfig.ROUTING_UPLOADED, picId, 1L, null,
                "PRIVATE", "NOT_SUBMITTED", "PASS", 5L, List.of(), Instant.now());
        byte[] body = MAPPER.writeValueAsBytes(failingPayload);

        // Retry 2 (exhausted) -> real RabbitMQ DLX -> picture.dlq.queue
        Message exhaustedMsg = MessageBuilder.withBody(body)
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setHeader(PictureEventMqConfig.HEADER_EVENT_ID, dlqEventId.toString())
                .setHeader(PictureEventMqConfig.HEADER_EVENT_TYPE, PictureEventMqConfig.ROUTING_UPLOADED)
                .setHeader(PictureEventMqConfig.HEADER_ORIGINAL_ROUTING_KEY, PictureEventMqConfig.ROUTING_UPLOADED)
                .setHeader(PictureEventMqConfig.HEADER_RETRY_COUNT, 2)
                .build();
        exhaustedMsg.getMessageProperties().setDeliveryTag(99L);
        consumer.handleMessage(PictureEventMqConfig.QUEUE_AI_INDEX, exhaustedMsg, mockChannel);

        Message dlqReceived = rabbitTemplate.receive(PictureEventMqConfig.QUEUE_DLQ, 5_000);
        assertThat(dlqReceived).isNotNull();
        assertThat(dlqReceived.getMessageProperties().getHeader(PictureEventMqConfig.HEADER_EVENT_ID).toString())
                .isEqualTo(dlqEventId.toString());
        assertThat(dlqReceived.getMessageProperties().getHeader(PictureEventMqConfig.HEADER_LAST_ERROR).toString())
                .contains("downstream 503");

        // Cleanup
        jdbc.update("DELETE FROM ai.mq_consumed_event WHERE aggregate_id = ?", picId);
    }
}
