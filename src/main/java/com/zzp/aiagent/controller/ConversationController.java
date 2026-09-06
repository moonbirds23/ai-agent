package com.zzp.aiagent.controller;

import com.zzp.aiagent.common.*;
import com.zzp.aiagent.repository.ChatHistoryRepository;
import com.zzp.aiagent.security.*;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("!test")
@RequestMapping("/api/v1/ai/conversations")
@RequiredArgsConstructor
public class ConversationController {
    private final ChatHistoryRepository history;
    private final com.zzp.aiagent.manager.RedisChatMemory memory;
    private final com.zzp.aiagent.conversation.ConversationStore conversations;
    @PostMapping public BaseResponse<?> create(){return ResultUtils.success(java.util.Map.of("conversationId",conversations.create()));}
    @GetMapping("/{conversationId}/turns/{turnId}") public BaseResponse<?> turn(@PathVariable String conversationId,@PathVariable String turnId){return ResultUtils.success(conversations.status(conversationId,turnId));}
    @GetMapping
    public BaseResponse<?> list(@RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="20") int pageSize) {
        com.zzp.aiagent.common.ThrowUtils.throwIf(page<1 || pageSize<1 || pageSize>100,
                com.zzp.aiagent.exception.ErrorCode.PARAMS_ERROR);
        return ResultUtils.success(history.listOwned(Math.multiplyExact(page-1,pageSize),pageSize));
    }
    @GetMapping("/{conversationId}/messages")
    public BaseResponse<?> messages(@PathVariable String conversationId) {
        String key=ConversationKeys.owned(VerifiedIdentity.current().userId(),conversations.resolve(conversationId).toString());
        var records=history.findByConversation(key,100).stream().map(r ->
                new com.zzp.aiagent.model.dto.memory.ChatMessageRecord(r.id(),conversationId,r.role(),r.content(),r.imageRefs(),r.metadata(),r.createdAt())).toList();
        return ResultUtils.success(records);
    }
    @DeleteMapping("/{conversationId}")
    public BaseResponse<Boolean> delete(@PathVariable String conversationId) {
        memory.clear(ConversationKeys.owned(VerifiedIdentity.current().userId(),conversations.resolve(conversationId).toString()));
        return ResultUtils.success(true);
    }
}
