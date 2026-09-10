package com.zzp.aiagent.usage;

import com.zzp.aiagent.model.dto.chat.ChatRequest;

public enum UsageAction {
    TEXT_CHAT,
    IMAGE_ANALYSIS,
    TEXT_TO_IMAGE,
    REFERENCE_TO_IMAGE,
    GALLERY_SEMANTIC_SEARCH;

    public static UsageAction from(ChatRequest request) {
        String mode = request.mode();
        if (ChatRequest.MODE_IMAGE_ANALYSIS.equals(mode)) return IMAGE_ANALYSIS;
        if (ChatRequest.MODE_IMAGE_GENERATION.equals(mode) || Boolean.TRUE.equals(request.generationMode())) {
            return request.referencePictureIds() == null || request.referencePictureIds().isEmpty()
                    ? TEXT_TO_IMAGE : REFERENCE_TO_IMAGE;
        }
        return TEXT_CHAT;
    }
}
