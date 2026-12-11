package com.zzp.aiagent.usage;

import java.util.UUID;

public record UsageReservation(long id, long userId, UUID conversationId, UUID turnId, String requestKey,
                               UsageAction action, long reservedUnits, long reservedCostMicros,
                               String provider, String model, String providerExecutionState, String status,
                               boolean estimated) {}
