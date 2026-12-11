package com.zzp.aiagent.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.config.RedisRateLimiter;
import com.zzp.aiagent.core.CorePictureClient;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.image.VisionAnalysisResult;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.service.VisionAnalysisService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Executes idempotent, version-ordered asynchronous synchronization of {@code ai.picture_ai_profile}
 * and {@code ai.picture_vector_store} for RabbitMQ picture lifecycle events.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Event deduplication via {@code ai.mq_consumed_event(event_id)}</li>
 *   <li>Numeric {@code source_version} comparison preventing out-of-order overwrites</li>
 *   <li>System-to-system Core API access without storing or requiring user Bearer tokens</li>
 *   <li>Zero DB transaction held across Vision LLM or Embedding HTTP calls</li>
 * </ul></p>
 */
@Service
@Slf4j
public class PictureEventSyncService {

    public enum ProcessOutcome {
        PROCESSED,
        DUPLICATE_IGNORED,
        STALE_VERSION_IGNORED,
        SKIPPED_NON_RETRYABLE
    }

    public static final class RetryableEventException extends RuntimeException {
        public RetryableEventException(String message, Throwable cause) {
            super(message, cause);
        }

        public RetryableEventException(String message) {
            super(message);
        }
    }

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final CorePictureClient coreClient;
    private final VisionAnalysisService visionAnalysisService;
    private final VectorStore vectorStore;
    private final RedisRateLimiter redisRateLimiter;
    private final ObjectMapper objectMapper;
    private final int visionRateLimitPerMinute;

    public PictureEventSyncService(
            @Autowired(required = false) JdbcTemplate jdbcTemplate,
            @Autowired(required = false) TransactionTemplate transactionTemplate,
            @Autowired(required = false) CorePictureClient coreClient,
            @Autowired(required = false) VisionAnalysisService visionAnalysisService,
            @Autowired(required = false) VectorStore vectorStore,
            @Autowired(required = false) RedisRateLimiter redisRateLimiter,
            ObjectMapper objectMapper,
            @Value("${app.mq.vision-rate-limit-per-minute:30}") int visionRateLimitPerMinute) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.coreClient = coreClient;
        this.visionAnalysisService = visionAnalysisService;
        this.vectorStore = vectorStore;
        this.redisRateLimiter = redisRateLimiter;
        this.objectMapper = objectMapper;
        this.visionRateLimitPerMinute = Math.max(1, visionRateLimitPerMinute);
    }

    public ProcessOutcome processEvent(PictureEventMessage event) {
        if (event == null || event.eventId() == null || event.pictureId() == null || event.eventType() == null) {
            log.warn("[PictureEventSync] malformed event payload, skipping non-retryably: {}", event);
            return ProcessOutcome.SKIPPED_NON_RETRYABLE;
        }
        long incomingVersion = event.sourceVersion() == null ? 1L : event.sourceVersion();

        if (isAlreadyConsumed(event.eventId())) {
            log.info("[PictureEventSync] duplicate event ignored eventId={} pictureId={}",
                    event.eventId(), event.pictureId());
            return ProcessOutcome.DUPLICATE_IGNORED;
        }

        if (isStaleVersion(event.pictureId(), incomingVersion)) {
            log.info("[PictureEventSync] stale out-of-order event ignored eventId={} pictureId={} incomingVersion={}",
                    event.eventId(), event.pictureId(), incomingVersion);
            markConsumed(event, "STALE_IGNORED");
            return ProcessOutcome.STALE_VERSION_IGNORED;
        }

        return switch (event.eventType()) {
            case PictureEventMqConfig.ROUTING_UPLOADED, PictureEventMqConfig.ROUTING_UPDATED ->
                    handleIndexEvent(event, incomingVersion);
            case PictureEventMqConfig.ROUTING_VISIBILITY_CHANGED ->
                    handleVisibilityChanged(event, incomingVersion);
            case PictureEventMqConfig.ROUTING_DELETED ->
                    handleDeleted(event);
            default -> {
                log.warn("[PictureEventSync] unknown eventType={} eventId={}", event.eventType(), event.eventId());
                markConsumed(event, "UNKNOWN_SKIPPED");
                yield ProcessOutcome.SKIPPED_NON_RETRYABLE;
            }
        };
    }

    private ProcessOutcome handleIndexEvent(PictureEventMessage event, long incomingVersion) {
        if (coreClient == null || visionAnalysisService == null) {
            throw new RetryableEventException("AI indexing dependencies are not initialized");
        }
        if (redisRateLimiter != null && !redisRateLimiter.tryAcquire("mq:vision", "global", visionRateLimitPerMinute)) {
            throw new RetryableEventException("MQ vision rate limit reached; deferring to retry queue");
        }

        GalleryPicture picture;
        byte[] imageBytes;
        try {
            picture = coreClient.getSystemPictureMetadata(event.pictureId());
            long liveVersion = parseVersion(picture.resourceVersion(), incomingVersion);
            if (liveVersion > incomingVersion) {
                log.info("[PictureEventSync] core already at newer version={} > eventVersion={} pictureId={}",
                        liveVersion, incomingVersion, event.pictureId());
                markConsumed(event, "STALE_IGNORED");
                return ProcessOutcome.STALE_VERSION_IGNORED;
            }
            if (!"PASS".equals(event.moderationState()) && event.moderationState() != null) {
                log.info("[PictureEventSync] skipping non-PASS pictureId={} moderationState={}",
                        event.pictureId(), event.moderationState());
                markConsumed(event, "MODERATION_SKIPPED");
                return ProcessOutcome.SKIPPED_NON_RETRYABLE;
            }
            imageBytes = coreClient.getSystemPictureContent(event.pictureId());
        } catch (BusinessException biz) {
            if (biz.getCode() == ErrorCode.RESOURCE_NOT_FOUND.getCode()
                    || biz.getCode() == ErrorCode.CONTENT_REVIEW_REQUIRED.getCode()
                    || biz.getCode() == ErrorCode.CONTENT_BLOCKED.getCode()
                    || biz.getCode() == ErrorCode.PARAMS_ERROR.getCode()) {
                log.info("[PictureEventSync] non-retryable core response pictureId={} code={}",
                        event.pictureId(), biz.getCode());
                markConsumed(event, "NON_RETRYABLE");
                return ProcessOutcome.SKIPPED_NON_RETRYABLE;
            }
            throw new RetryableEventException("Transient core error for pictureId=" + event.pictureId(), biz);
        }

        // Vision model call runs completely outside DB transaction.
        String ext = picture.picFormat() != null ? picture.picFormat() : "png";
        String contentType = contentTypeFromExt(ext);
        String imageBase64 = "data:" + contentType + ";base64," + Base64.getEncoder().encodeToString(imageBytes);
        VisionAnalysisResult analysis;
        try {
            analysis = visionAnalysisService.analyze(null, imageBase64, null);
        } catch (RuntimeException failure) {
            throw new RetryableEventException("Vision model transient failure for pictureId=" + event.pictureId(), failure);
        }

        String indexText = buildIndexText(picture, analysis);
        long effectiveVersion = parseVersion(picture.resourceVersion(), incomingVersion);

        // Short atomic transaction: double-check idempotency + version, upsert profile, mark consumed.
        ProcessOutcome committed = inShortTransaction(() -> {
            if (isAlreadyConsumed(event.eventId())) {
                return ProcessOutcome.DUPLICATE_IGNORED;
            }
            if (isStaleVersion(event.pictureId(), effectiveVersion)) {
                insertConsumedRow(event, "STALE_IGNORED");
                return ProcessOutcome.STALE_VERSION_IGNORED;
            }
            upsertProfile(picture, analysis, indexText, effectiveVersion, 0);
            insertConsumedRow(event, "CONSUMED");
            return ProcessOutcome.PROCESSED;
        });

        if (committed != ProcessOutcome.PROCESSED) {
            return committed;
        }

        // Vector upsert runs outside DB tx (calls embedding API); failure throws retryable if desired
        // or marks vector_status = -1 and reports status.
        String vectorStatus = "READY";
        if (vectorStore != null) {
            try {
                upsertVector(picture, analysis, indexText, effectiveVersion);
                jdbcTemplate.update("UPDATE ai.picture_ai_profile SET vector_status = 1, update_time = NOW() WHERE picture_id = ?",
                        event.pictureId());
            } catch (RuntimeException vectorFailure) {
                log.warn("[PictureEventSync] vector upsert failed pictureId={}: {}",
                        event.pictureId(), vectorFailure.getMessage());
                jdbcTemplate.update("UPDATE ai.picture_ai_profile SET vector_status = -1, update_time = NOW() WHERE picture_id = ?",
                        event.pictureId());
                vectorStatus = "FAILED";
            }
        }

        try {
            coreClient.reportSystemProfileStatus(event.pictureId(), effectiveVersion, "READY", vectorStatus);
        } catch (RuntimeException callbackFailure) {
            log.warn("[PictureEventSync] profile-status callback failed pictureId={}: {}",
                    event.pictureId(), callbackFailure.getMessage());
        }
        return ProcessOutcome.PROCESSED;
    }

    private ProcessOutcome handleVisibilityChanged(PictureEventMessage event, long incomingVersion) {
        return inShortTransaction(() -> {
            if (isAlreadyConsumed(event.eventId())) {
                return ProcessOutcome.DUPLICATE_IGNORED;
            }
            if (isStaleVersion(event.pictureId(), incomingVersion)) {
                insertConsumedRow(event, "STALE_IGNORED");
                return ProcessOutcome.STALE_VERSION_IGNORED;
            }
            String docId = uuidForPicture(event.pictureId()).toString();
            boolean rejectedOrUnsafe = "REJECTED".equalsIgnoreCase(event.reviewStatus())
                    || (event.moderationState() != null && !"PASS".equalsIgnoreCase(event.moderationState()));
            if (rejectedOrUnsafe) {
                jdbcTemplate.update("DELETE FROM ai.picture_vector_store WHERE id = ?::uuid", docId);
                jdbcTemplate.update("""
                        UPDATE ai.picture_ai_profile
                        SET visibility = COALESCE(?, visibility),
                            review_status = COALESCE(?, review_status),
                            source_version = ?,
                            vector_status = 0,
                            update_time = NOW()
                        WHERE picture_id = ?
                        """, event.visibility(), event.reviewStatus(), String.valueOf(incomingVersion), event.pictureId());
            } else {
                Map<String, Object> patch = new LinkedHashMap<>();
                if (event.visibility() != null) patch.put("visibility", event.visibility());
                if (event.reviewStatus() != null) patch.put("reviewStatus", event.reviewStatus());
                patch.put("resourceVersion", String.valueOf(incomingVersion));
                try {
                    String patchJson = objectMapper.writeValueAsString(patch);
                    jdbcTemplate.update("""
                            UPDATE ai.picture_vector_store
                            SET metadata = (COALESCE(metadata::jsonb, '{}'::jsonb) || ?::jsonb)::json
                            WHERE id = ?::uuid
                            """, patchJson, docId);
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("Failed serializing vector metadata patch", e);
                }
                jdbcTemplate.update("""
                        UPDATE ai.picture_ai_profile
                        SET visibility = COALESCE(?, visibility),
                            review_status = COALESCE(?, review_status),
                            source_version = ?,
                            update_time = NOW()
                        WHERE picture_id = ?
                        """, event.visibility(), event.reviewStatus(), String.valueOf(incomingVersion), event.pictureId());
            }
            insertConsumedRow(event, "CONSUMED");
            return ProcessOutcome.PROCESSED;
        });
    }

    private ProcessOutcome handleDeleted(PictureEventMessage event) {
        return inShortTransaction(() -> {
            if (isAlreadyConsumed(event.eventId())) {
                return ProcessOutcome.DUPLICATE_IGNORED;
            }
            String docId = uuidForPicture(event.pictureId()).toString();
            jdbcTemplate.update("DELETE FROM ai.picture_vector_store WHERE id = ?::uuid", docId);
            jdbcTemplate.update("DELETE FROM ai.picture_ai_profile WHERE picture_id = ?", event.pictureId());
            insertConsumedRow(event, "CONSUMED");
            return ProcessOutcome.PROCESSED;
        });
    }

    private boolean isAlreadyConsumed(UUID eventId) {
        if (jdbcTemplate == null) return false;
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai.mq_consumed_event WHERE event_id = ?",
                Integer.class, eventId);
        return count != null && count > 0;
    }

    private boolean isStaleVersion(long pictureId, long incomingVersion) {
        if (jdbcTemplate == null) return false;
        Long maxConsumed = jdbcTemplate.queryForObject(
                "SELECT MAX(source_version) FROM ai.mq_consumed_event WHERE aggregate_id = ? AND status = 'CONSUMED'",
                Long.class, pictureId);
        if (maxConsumed != null && incomingVersion < maxConsumed) {
            return true;
        }
        List<String> profileVersions = jdbcTemplate.queryForList(
                "SELECT source_version FROM ai.picture_ai_profile WHERE picture_id = ?",
                String.class, pictureId);
        if (!profileVersions.isEmpty()) {
            long currentProfileVersion = parseVersion(profileVersions.getFirst(), 0L);
            return incomingVersion < currentProfileVersion;
        }
        return false;
    }

    private void markConsumed(PictureEventMessage event, String status) {
        inShortTransaction(() -> {
            insertConsumedRow(event, status);
            return null;
        });
    }

    private void insertConsumedRow(PictureEventMessage event, String status) {
        if (jdbcTemplate == null) return;
        long version = event.sourceVersion() == null ? 1L : event.sourceVersion();
        jdbcTemplate.update("""
                INSERT INTO ai.mq_consumed_event (event_id, event_type, aggregate_id, source_version, status)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (event_id) DO NOTHING
                """, event.eventId(), event.eventType(), event.pictureId(), version, status);
    }

    private void upsertProfile(GalleryPicture picture, VisionAnalysisResult analysis,
                               String indexText, long version, int vectorStatus) {
        jdbcTemplate.update("""
                INSERT INTO ai.picture_ai_profile
                    (picture_id, subject, scene, style, colors, composition, lighting, mood,
                     image_prompt, index_text, vector_status, analyzed_at,
                     owner_user_id, space_id, visibility, review_status, source_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (picture_id) DO UPDATE SET
                    subject = EXCLUDED.subject,
                    scene = EXCLUDED.scene,
                    style = EXCLUDED.style,
                    colors = EXCLUDED.colors,
                    composition = EXCLUDED.composition,
                    lighting = EXCLUDED.lighting,
                    mood = EXCLUDED.mood,
                    image_prompt = EXCLUDED.image_prompt,
                    index_text = EXCLUDED.index_text,
                    vector_status = EXCLUDED.vector_status,
                    analyzed_at = EXCLUDED.analyzed_at,
                    update_time = NOW(),
                    owner_user_id = EXCLUDED.owner_user_id,
                    space_id = EXCLUDED.space_id,
                    visibility = EXCLUDED.visibility,
                    review_status = EXCLUDED.review_status,
                    source_version = EXCLUDED.source_version
                """,
                picture.id(), analysis.subject(), analysis.scene(), analysis.style(), analysis.colors(),
                analysis.composition(), analysis.lighting(), analysis.mood(), analysis.imagePrompt(),
                indexText, vectorStatus, Timestamp.valueOf(LocalDateTime.now()),
                picture.userId() != null ? picture.userId() : 0L,
                picture.spaceId(),
                picture.visibility() != null ? picture.visibility() : "PRIVATE",
                picture.reviewState() != null ? picture.reviewState() : "NOT_SUBMITTED",
                String.valueOf(version));
    }

    private void upsertVector(GalleryPicture picture, VisionAnalysisResult analysis,
                              String indexText, long version) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("pictureId", picture.id());
        metadata.put("_pictureId", picture.id());
        metadata.put("ownerUserId", picture.userId() != null ? picture.userId() : 0L);
        metadata.put("spaceId", picture.spaceId() == null ? 0L : picture.spaceId());
        metadata.put("visibility", picture.visibility() != null ? picture.visibility() : "PRIVATE");
        metadata.put("reviewStatus", picture.reviewState() != null ? picture.reviewState() : "NOT_SUBMITTED");
        metadata.put("resourceVersion", String.valueOf(version));
        metadata.put("subject", nullToEmpty(analysis.subject()));
        metadata.put("style", nullToEmpty(analysis.style()));
        metadata.put("colors", nullToEmpty(analysis.colors()));
        metadata.put("mood", nullToEmpty(analysis.mood()));

        Document doc = Document.builder()
                .id(uuidForPicture(picture.id()).toString())
                .text(indexText)
                .metadata(metadata)
                .build();
        vectorStore.add(List.of(doc));
    }

    private <T> T inShortTransaction(java.util.function.Supplier<T> action) {
        if (transactionTemplate == null) {
            return action.get();
        }
        return transactionTemplate.execute(status -> action.get());
    }

    static UUID uuidForPicture(Long pictureId) {
        return UUID.nameUUIDFromBytes(("picture:" + pictureId).getBytes(StandardCharsets.UTF_8));
    }

    private static long parseVersion(String raw, long fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String buildIndexText(GalleryPicture picture, VisionAnalysisResult analysis) {
        StringBuilder sb = new StringBuilder();
        append(sb, "名称", picture.name());
        append(sb, "简介", picture.introduction());
        append(sb, "分类", picture.category());
        if (picture.tags() != null && !picture.tags().isEmpty()) {
            append(sb, "标签", String.join(", ", picture.tags()));
        }
        append(sb, "主体", analysis.subject());
        append(sb, "场景", analysis.scene());
        append(sb, "风格", analysis.style());
        append(sb, "色彩", analysis.colors());
        append(sb, "构图", analysis.composition());
        append(sb, "光影", analysis.lighting());
        append(sb, "氛围", analysis.mood());
        append(sb, "可复用 Prompt", analysis.imagePrompt());
        return sb.toString().trim();
    }

    private static void append(StringBuilder sb, String label, String value) {
        if (value == null || value.isBlank()) return;
        if (!sb.isEmpty()) sb.append('\n');
        sb.append(label).append("：").append(value);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String contentTypeFromExt(String ext) {
        return switch (ext.toLowerCase()) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            case "bmp" -> "image/bmp";
            default -> "image/png";
        };
    }
}
