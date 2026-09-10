package com.zzp.aiagent.conversation;

import com.zzp.aiagent.core.CorePictureClient;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.memory.ChatMessageRecord;
import com.zzp.aiagent.model.dto.memory.ImageRef;
import com.zzp.aiagent.model.entity.GalleryPicture;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

/**
 * G3.5：历史交付物读取时的 core 再授权（展示层终审）。
 */
class ConversationArtifactGuardTest {

    private final CorePictureClient core = mock(CorePictureClient.class);
    private final ConversationArtifactGuard guard = new ConversationArtifactGuard(core);

    @Test
    void grantedPictureIdIsReturnedUnchanged() {
        when(core.authorize(anyList())).thenReturn(List.of(picture(42L)));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("pictureId", 42L);
        result.put("savedToGallery", true);
        result.put("message", "已生成");

        var out = guard.authorizeForDisplay(List.of(recordOf(List.of(ImageRef.gallery(42L)), Map.of("pictureId", 42L), result)));

        assertThat(out).hasSize(1);
        assertThat(out.getFirst().imageRefs()).containsExactly(ImageRef.gallery(42L));
        assertThat(out.getFirst().result()).containsEntry("pictureId", 42L)
                .doesNotContainKey(ConversationArtifactGuard.ARTIFACT_STATUS);
        assertThat(out.getFirst().metadata()).containsEntry("pictureId", 42L);
    }

    @Test
    void revokedPictureIdBecomesUnavailablePlaceholderWithoutIdentifiableFields() {
        when(core.authorize(anyList())).thenReturn(List.of());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("pictureId", 42L);
        result.put("imageUrl", "https://cos.example/signed/temporary");
        result.put("imageBase64", "AAAA");
        result.put("message", "已生成");
        result.put("savedToGallery", true);

        var out = guard.authorizeForDisplay(List.of(recordOf(List.of(ImageRef.gallery(42L)), Map.of("pictureId", 42L), result)));

        var sanitized = out.getFirst();
        assertThat(sanitized.imageRefs())
                .containsExactly(new ImageRef(ConversationArtifactGuard.TYPE_UNAVAILABLE, 42L, null));
        assertThat(sanitized.result())
                .doesNotContainKeys("pictureId", "imageUrl", "imageBase64", "thumbnailUrl", "url")
                .containsEntry(ConversationArtifactGuard.ARTIFACT_STATUS, ConversationArtifactGuard.TYPE_UNAVAILABLE)
                .containsEntry("message", "已生成");
        assertThat(sanitized.metadata()).doesNotContainKey("pictureId");
        assertThat(sanitized.content()).isEqualTo("assistant reply");
        assertThat(sanitized.turnId()).isEqualTo("turn-1");
    }

    @Test
    void onlyRevokedArtifactsAreDegradedAndIdsAreDeduplicated() {
        when(core.authorize(anyList())).thenReturn(List.of(picture(42L)));

        var out = guard.authorizeForDisplay(List.of(
                recordOf(List.of(ImageRef.gallery(42L)), Map.of(), Map.of("pictureId", 42L)),
                recordOf(List.of(ImageRef.gallery(43L)), Map.of(), Map.of("pictureId", 43L))));

        assertThat(out.get(0).imageRefs()).containsExactly(ImageRef.gallery(42L));
        assertThat(out.get(1).imageRefs())
                .containsExactly(new ImageRef(ConversationArtifactGuard.TYPE_UNAVAILABLE, 43L, null));
        assertThat(out.get(1).result()).doesNotContainKey("pictureId");
        verify(core).authorize(argThat(ids -> new HashSet<>(ids).equals(Set.of(42L, 43L))));
    }

    @Test
    void coreFailureFailsClosedForEveryReference() {
        when(core.authorize(anyList()))
                .thenThrow(new BusinessException(ErrorCode.SYSTEM_ERROR, "核心图片服务暂不可用"));

        var out = guard.authorizeForDisplay(List.of(
                recordOf(List.of(ImageRef.gallery(42L)), Map.of(), Map.of("pictureId", 42L))));

        assertThat(out.getFirst().imageRefs())
                .containsExactly(new ImageRef(ConversationArtifactGuard.TYPE_UNAVAILABLE, 42L, null));
        assertThat(out.getFirst().result())
                .containsEntry(ConversationArtifactGuard.ARTIFACT_STATUS, ConversationArtifactGuard.TYPE_UNAVAILABLE);
    }

    @Test
    void textDescriptionRefsAreNeverSentToCore() {
        var record = recordOf(List.of(ImageRef.textDescription("用户上传的风景照")), Map.of(), Map.of("type", "chat"));

        assertThat(guard.authorizeForDisplay(List.of(record))).isEqualTo(List.of(record));
        verifyNoInteractions(core);
    }

    @Test
    void messagesWithoutPictureIdsSkipCoreEntirely() {
        var record = recordOf(null, null, null);

        assertThat(guard.authorizeForDisplay(List.of(record))).isEqualTo(List.of(record));
        assertThat(guard.authorizeForDisplay(List.of())).isEmpty();
        assertThat(guard.authorizeForDisplay(null)).isEmpty();
        verifyNoInteractions(core);
    }

    // ── T4：turn 快照（GET /turns 与 /turns/{turnId}）同样要终审 ────────

    @Test
    void grantedTurnResultIsReturnedUnchanged() {
        when(core.authorize(anyList())).thenReturn(List.of(picture(42L)));
        var turn = turnOf("SUCCEEDED", 42L);

        assertThat(guard.authorizeTurnsForDisplay(List.of(turn))).containsExactly(turn);
        assertThat(guard.authorizeTurnForDisplay(turn)).isSameAs(turn);
    }

    @Test
    void revokedTurnResultBecomesUnavailablePlaceholderWithoutIdentifiableFields() {
        when(core.authorize(anyList())).thenReturn(List.of());

        var sanitized = guard.authorizeTurnForDisplay(turnOf("SUCCEEDED", 42L));

        assertThat(sanitized.turnId()).isEqualTo(TURN_ID);
        assertThat(sanitized.status()).isEqualTo("SUCCEEDED");
        assertThat(sanitized.result().type()).isEqualTo(ConversationArtifactGuard.TYPE_UNAVAILABLE);
        assertThat(sanitized.result().pictureId()).isNull();
        assertThat(sanitized.result().imageUrl()).isNull();
        assertThat(sanitized.result().imageBase64()).isNull();
        assertThat(sanitized.result().savedToGallery()).isFalse();
        // 其余展示字段保留，前端据此渲染「图片已不可用」而不是空白。
        assertThat(sanitized.result().message()).isEqualTo("已生成图片");
    }

    @Test
    void onlyRevokedTurnsAreDegradedAndTurnIdsAreAuthorizedInOneBatch() {
        when(core.authorize(anyList())).thenReturn(List.of(picture(42L)));

        var out = guard.authorizeTurnsForDisplay(List.of(turnOf("SUCCEEDED", 42L), turnOf("SUCCEEDED", 43L)));

        assertThat(out.get(0).result().pictureId()).isEqualTo(42L);
        assertThat(out.get(1).result().pictureId()).isNull();
        verify(core).authorize(argThat(ids -> new HashSet<>(ids).equals(Set.of(42L, 43L))));
    }

    @Test
    void turnsWithoutPictureIdsOrCoreOutageNeverLeakAStaleUrl() {
        // 无 pictureId 的 turn（普通对话）完全不触发 core。
        assertThat(guard.authorizeTurnsForDisplay(List.of(turnOf("SUCCEEDED", null)))).hasSize(1);
        assertThat(guard.authorizeTurnsForDisplay(List.of())).isEmpty();
        assertThat(guard.authorizeTurnsForDisplay(null)).isEmpty();
        assertThat(guard.authorizeTurnForDisplay(null)).isNull();
        verifyNoInteractions(core);

        // core 不可用 → fail-closed：不回退历史 URL/浏览器缓存。
        when(core.authorize(anyList())).thenThrow(new BusinessException(ErrorCode.SYSTEM_ERROR, "core down"));
        assertThat(guard.authorizeTurnForDisplay(turnOf("SUCCEEDED", 42L)).result().pictureId()).isNull();
    }

    private static final UUID TURN_ID = UUID.fromString("00000000-0000-0000-0000-0000000000aa");

    private static ConversationStore.TurnView turnOf(String status, Long pictureId) {
        return new ConversationStore.TurnView(TURN_ID, UUID.randomUUID(), "request-key", 1L, status,
                new com.zzp.aiagent.model.vo.ChatResponseVO("conversation", "image_generated", "已生成图片",
                        pictureId == null ? null : "/api/v1/pictures/" + pictureId + "/content", null,
                        TURN_ID.toString(), pictureId, true),
                java.time.OffsetDateTime.now(), java.time.OffsetDateTime.now());
    }

    private static ChatMessageRecord recordOf(List<ImageRef> refs, Map<String, Object> metadata, Map<String, Object> result) {
        return new ChatMessageRecord(1L, "user-7:conversation", "ASSISTANT", "assistant reply",
                refs, metadata, LocalDateTime.now(), "turn-1", result);
    }

    private static GalleryPicture picture(long id) {
        return new GalleryPicture(id, null, null, "name", null, null, List.of(), 1L, 1, 1, 1.0, "png",
                1L, 0L, 1, null, "UPLOAD", false, null, null, "MAIN", "hash");
    }
}
