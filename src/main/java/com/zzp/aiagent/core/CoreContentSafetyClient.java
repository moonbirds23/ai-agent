package com.zzp.aiagent.core;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Dedicated AI-to-core safety boundary; owns no Tencent credentials or policy. */
@Component
@Profile("!test")
@RequiredArgsConstructor
public class CoreContentSafetyClient {
    private final CorePictureClient core;

    public void requireSafeText(String content, String subjectRef, String idempotencyKey) {
        core.requireSafeText(content, subjectRef, idempotencyKey);
    }
}
