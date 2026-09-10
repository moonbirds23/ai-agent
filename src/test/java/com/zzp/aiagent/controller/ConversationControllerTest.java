package com.zzp.aiagent.controller;

import com.zzp.aiagent.common.BaseResponse;
import com.zzp.aiagent.conversation.ConversationArtifactGuard;
import com.zzp.aiagent.conversation.ConversationStore;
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
import static org.mockito.ArgumentMatchers.anyList;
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
}
