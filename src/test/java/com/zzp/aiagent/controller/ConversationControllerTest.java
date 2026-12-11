package com.zzp.aiagent.controller;

import com.zzp.aiagent.common.BaseResponse;
import com.zzp.aiagent.conversation.ConversationArtifactGuard;
import com.zzp.aiagent.conversation.ConversationStore;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.manager.RedisChatMemory;
import com.zzp.aiagent.model.dto.memory.ChatMessageRecord;
import com.zzp.aiagent.model.dto.memory.ImageRef;
import com.zzp.aiagent.repository.ChatHistoryRepository;
import com.zzp.aiagent.security.VerifiedIdentity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * G3.4/G3.5 控制器接线：DELETE 走归档而不是只清缓存；messages 必须经过 core 再授权。
 */
class ConversationControllerTest {

    private static final long OWNER = 7001L;

    private ChatHistoryRepository history;
    private RedisChatMemory memory;
    private ConversationStore conversations;
    private ConversationArtifactGuard artifacts;
    private ConversationController controller;

    @BeforeEach
    void setUp() {
        history = mock(ChatHistoryRepository.class);
        memory = mock(RedisChatMemory.class);
        conversations = mock(ConversationStore.class);
        artifacts = mock(ConversationArtifactGuard.class);
        controller = new ConversationController(history, memory, conversations, artifacts);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(VerifiedIdentity.ATTRIBUTE, new VerifiedIdentity(OWNER, "test-token", () -> {}));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void deleteArchivesTheConversationBeforeEvictingTheCachedTranscript() {
        UUID conversationId = UUID.randomUUID();
        String key = "user-" + OWNER + ":" + conversationId;
        when(conversations.resolve(conversationId.toString())).thenReturn(conversationId);
        when(conversations.archive(key)).thenReturn(true);

        BaseResponse<Boolean> response = controller.delete(conversationId.toString());

        assertThat(response.getData()).isTrue();
        var order = inOrder(conversations, memory);
        order.verify(conversations).archive(key);
        order.verify(memory).clear(key);
    }

    @Test
    void messagesReturnsCoreReauthorizedRecordsForTheOwnedConversation() {
        UUID conversationId = UUID.randomUUID();
        String key = "user-" + OWNER + ":" + conversationId;
        when(conversations.resolve(conversationId.toString())).thenReturn(conversationId);
        when(history.findByConversation(key, 100)).thenReturn(List.of(new ChatMessageRecord(
                1L, key, "ASSISTANT", "done", List.of(ImageRef.gallery(42L)), Map.of(),
                LocalDateTime.now(), "turn-1", Map.of("pictureId", 42L))));
        var sanitized = new ChatMessageRecord(1L, conversationId.toString(), "ASSISTANT", "done",
                List.of(new ImageRef(ConversationArtifactGuard.TYPE_UNAVAILABLE, 42L, null)), Map.of(),
                LocalDateTime.now(), "turn-1", Map.of(ConversationArtifactGuard.ARTIFACT_STATUS,
                ConversationArtifactGuard.TYPE_UNAVAILABLE));
        when(artifacts.authorizeForDisplay(anyList())).thenReturn(List.of(sanitized));

        BaseResponse<?> response = controller.messages(conversationId.toString());

        assertThat((List<?>) response.getData()).hasSize(1);
        verify(artifacts).authorizeForDisplay(argThat(records -> records.size() == 1
                && conversationId.toString().equals(records.getFirst().conversationId())
                && "turn-1".equals(records.getFirst().turnId())));
    }

    // ── T4：turn 快照读取同样经 ConversationArtifactGuard 再授权 ─────────

    @Test
    void turnsListIsCoreReauthorizedBeforeItReachesTheClient() {
        var stored = List.of(turn("SUCCEEDED", 42L));
        var revoked = List.of(turn(ConversationArtifactGuard.TYPE_UNAVAILABLE, 42L));
        when(conversations.list("c-1", 0, 20)).thenReturn(stored);
        when(artifacts.authorizeTurnsForDisplay(stored)).thenReturn(revoked);

        BaseResponse<?> response = controller.turns("c-1", 1, 20);

        assertThat((List<?>) response.getData()).isEqualTo(revoked);
        verify(conversations).list("c-1", 0, 20);
        verify(artifacts).authorizeTurnsForDisplay(stored);
    }

    @Test
    void singleTurnIsCoreReauthorizedAndPaginatedGuardRejectsBadPages() {
        var stored = turn("SUCCEEDED", 42L);
        when(conversations.status("c-1", "t-1")).thenReturn(stored);
        when(artifacts.authorizeTurnForDisplay(stored)).thenReturn(stored);

        assertThat(controller.turn("c-1", "t-1").getData()).isSameAs(stored);
        verify(artifacts).authorizeTurnForDisplay(stored);

        // 非法分页在触达 ConversationStore 之前就被拒绝。
        assertThatThrownBy(() -> controller.turns("c-1", 0, 20))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));
        verify(conversations, never()).list(anyString(), anyInt(), anyInt());
    }

    private static ConversationStore.TurnView turn(String type, Long pictureId) {
        UUID turnId = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
        return new ConversationStore.TurnView(turnId, UUID.randomUUID(), "request-key", 1L, "SUCCEEDED",
                new com.zzp.aiagent.model.vo.ChatResponseVO("c-1", type, "已生成图片",
                        pictureId == null ? null : "/api/v1/pictures/" + pictureId + "/content", null,
                        turnId.toString(), pictureId, true),
                java.time.OffsetDateTime.now(), java.time.OffsetDateTime.now());
    }
}
