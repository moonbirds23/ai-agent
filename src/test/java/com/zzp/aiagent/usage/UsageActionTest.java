package com.zzp.aiagent.usage;

import com.zzp.aiagent.model.dto.chat.ChatRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class UsageActionTest {
    @Test void mapsStableActions() {
        assertThat(UsageAction.from(request("chat", null))).isEqualTo(UsageAction.TEXT_CHAT);
        assertThat(UsageAction.from(request("image_analysis", null))).isEqualTo(UsageAction.IMAGE_ANALYSIS);
        assertThat(UsageAction.from(request("image_generation", null))).isEqualTo(UsageAction.TEXT_TO_IMAGE);
        assertThat(UsageAction.from(request("image_generation", List.of(1L)))).isEqualTo(UsageAction.REFERENCE_TO_IMAGE);
    }
    private ChatRequest request(String mode, List<Long> refs) {
        return new ChatRequest("prompt", null, false, null, null, mode, refs, true, null, null, true);
    }
}
