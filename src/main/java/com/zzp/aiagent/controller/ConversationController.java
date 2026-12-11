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
    private final com.zzp.aiagent.conversation.ConversationArtifactGuard artifacts;
    @PostMapping public BaseResponse<?> create(){return ResultUtils.success(java.util.Map.of("conversationId",conversations.create()));}
    @GetMapping("/{conversationId}/turns/{turnId}")
    public BaseResponse<?> turn(@PathVariable String conversationId,@PathVariable String turnId){
        // T4：turn 的 result（pictureId/imageUrl）只是「写入当时有权」，展示前同样要经 core 终审；
        // 撤权/删除 → result 降级为 UNAVAILABLE 占位，客户端拿不到可拼旧 URL 的字段。
        return ResultUtils.success(artifacts.authorizeTurnForDisplay(conversations.status(conversationId,turnId)));
    }
    @GetMapping("/{conversationId}/turns")
    public BaseResponse<?> turns(@PathVariable String conversationId,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){
        ThrowUtils.throwIf(page<1 || pageSize<1 || pageSize>100,com.zzp.aiagent.exception.ErrorCode.PARAMS_ERROR);
        return ResultUtils.success(artifacts.authorizeTurnsForDisplay(
                conversations.list(conversationId,Math.multiplyExact(page-1,pageSize),pageSize)));
    }
    @PostMapping("/{conversationId}/turns/{turnId}/cancel")
    public BaseResponse<?> cancel(@PathVariable String conversationId,@PathVariable String turnId){
        return ResultUtils.success(conversations.cancel(conversationId,turnId));
    }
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
                new com.zzp.aiagent.model.dto.memory.ChatMessageRecord(r.id(),conversationId,r.role(),r.content(),
                        r.imageRefs(),r.metadata(),r.createdAt(),r.turnId(),r.result())).toList();
        // G3.5：历史里的 pictureId 只代表写入当时有权，展示前逐批送 core 终审；
        // 撤权/删除/不可访问的引用降级为 UNAVAILABLE 占位，不回退浏览器缓存。
        return ResultUtils.success(artifacts.authorizeForDisplay(records));
    }
    @DeleteMapping("/{conversationId}")
    public BaseResponse<Boolean> delete(@PathVariable String conversationId) {
        String key=ConversationKeys.owned(VerifiedIdentity.current().userId(),conversations.resolve(conversationId).toString());
        // G3.4：先取消未完成 turn 再归档（ARCHIVED），使会话列表不可见且不可恢复访问。
        boolean archived=conversations.archive(key);
        // 丢弃 Redis 中的会话副本并补齐软删除标记；PG 是事实源，读取路径都会先校验 ACTIVE。
        memory.clear(key);
        return ResultUtils.success(archived);
    }
}
