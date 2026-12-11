package com.zzp.aiagent.mq;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Picture lifecycle event emitted by {@code Picture-Backend} Transactional Outbox.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PictureEventMessage(
        UUID eventId,
        String eventType,
        Long pictureId,
        Long ownerUserId,
        Long spaceId,
        String visibility,
        String reviewStatus,
        String moderationState,
        Long sourceVersion,
        List<String> objectKeys,
        Instant occurredAt
) {}
