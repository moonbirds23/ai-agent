package com.zzp.aiagent.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.model.dto.memory.ChatMessageRecord;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationContractTest {

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @Test
    void turnViewUsesStableTurnIdField() throws Exception {
        UUID turnId = UUID.randomUUID();
        var view = new ConversationStore.TurnView(turnId, UUID.randomUUID(), "request-key", 1,
                "SUCCEEDED", null, OffsetDateTime.now(ZoneOffset.UTC), OffsetDateTime.now(ZoneOffset.UTC));

        var tree = json.readTree(json.writeValueAsBytes(view));

        assertThat(tree.path("turnId").asText()).isEqualTo(turnId.toString());
        assertThat(tree.has("id")).isFalse();
    }

    @Test
    void historyMessageCarriesTurnAndFinalResult() throws Exception {
        var record = new ChatMessageRecord(1L, "conversation", "ASSISTANT", "done", null, Map.of(),
                LocalDateTime.now(), "turn-1", Map.of("pictureId", 42L, "savedToGallery", true));

        var tree = json.readTree(json.writeValueAsBytes(record));

        assertThat(tree.path("turnId").asText()).isEqualTo("turn-1");
        assertThat(tree.path("result").path("pictureId").asLong()).isEqualTo(42L);
    }
}
