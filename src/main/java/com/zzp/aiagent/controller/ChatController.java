package com.zzp.aiagent.controller;

import com.zzp.aiagent.common.BaseResponse;
import com.zzp.aiagent.common.ResultUtils;
import com.zzp.aiagent.model.dto.chat.ChatRequest;
import com.zzp.aiagent.model.vo.ChatResponseVO;
import com.zzp.aiagent.model.vo.StreamEventVO;
import com.zzp.aiagent.service.ChatService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.UUID;

@Profile("!test")
@RestController
@RequestMapping("/api/v1/ai/chat")
@RequiredArgsConstructor
@Tag(name = "AI对话", description = "云图库AI图片生成对话接口")
public class ChatController {

    private final ChatService chatService;
    private final com.zzp.aiagent.repository.GalleryPictureRepository pictures;
    private final com.zzp.aiagent.conversation.ConversationStore conversations;
    private final com.fasterxml.jackson.databind.ObjectMapper json;

    @PostMapping
    @Operation(summary = "非流式对话", description = "发送消息并等待完整结构化回复")
    public BaseResponse<ChatResponseVO> chat(@Valid @RequestBody ChatRequest request,
            @org.springframework.web.bind.annotation.RequestHeader(value="X-Idempotency-Key",required=false) String requestKey) {
        var identity = com.zzp.aiagent.security.VerifiedIdentity.current();
        try(var scope=com.zzp.aiagent.security.UserExecutionContext.open(identity)) {
            validateReferences(request,identity);
            var turn=conversations.begin(request.chatId(),requestKey==null?UUID.randomUUID().toString():requestKey,hash(request));
            if(turn.result()!=null)return ResultUtils.success(turn.result());
            var execution=turn.execution();
            try {
                var result=reactor.core.publisher.Mono.fromCallable(()->{
                    try(var user=com.zzp.aiagent.security.UserExecutionContext.open(identity);
                        var current=com.zzp.aiagent.conversation.TurnExecutionContext.open(execution)) {
                        com.zzp.aiagent.security.UserExecutionContext.requireFreshUserId();
                        var value=externalResponse(chatService.chat(withChatId(request,turn.key()),turn.key()),turn);
                        conversations.complete(turn,execution,value);
                        return value;
                    }
                }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()).timeout(java.time.Duration.ofSeconds(120)).block();
                return ResultUtils.success(result);
            } catch(RuntimeException failed){conversations.stop(turn,"FAILED");throw failed;}
        }
    }
    public BaseResponse<ChatResponseVO> chat(ChatRequest request){return chat(request,null);}

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "流式对话(SSE)", description = "SSE流式推送，首事件为chatId，中间为token，结尾为done")
    // SSE是持续连接，无法用BaseResponse包装：首条data:发出后HTTP首部已定，错误通过流内StreamEventVO(type="error")传递
    public Flux<StreamEventVO> chatStream(@Valid @RequestBody ChatRequest request,
            @org.springframework.web.bind.annotation.RequestHeader(value="X-Idempotency-Key",required=false) String requestKey) {
        var identity = com.zzp.aiagent.security.VerifiedIdentity.current();
        validateReferences(request,identity);
        String acceptedKey=requestKey==null?UUID.randomUUID().toString():requestKey;
        return Flux.usingWhen(
                reactor.core.publisher.Mono.fromCallable(()->conversations.begin(request.chatId(),acceptedKey,hash(request)))
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()),
                turn -> {
                    if(turn.result()!=null)return Flux.just(event("completed",null,turn.result(),turn));
                    var execution=turn.execution();
                    return Flux.concat(Flux.just(event("started",null,null,turn)),
                        Flux.defer(()->{
                            com.zzp.aiagent.security.UserExecutionContext.requireFreshUserId();
                            return chatService.chatStream(withChatId(request,turn.key()),turn.key());
                        })
                            .publishOn(reactor.core.scheduler.Schedulers.boundedElastic(),1)
                            .map(value -> {
                                com.zzp.aiagent.security.UserExecutionContext.requireUserId();
                                Object data=value.data();
                                if(data instanceof ChatResponseVO response) data=externalResponse(response,turn);
                                if("done".equals(value.type()))conversations.complete(turn,execution,(ChatResponseVO)data);
                                if("error".equals(value.type()))conversations.stop(turn,"FAILED");
                                String type=switch(value.type()){case "chatId"->"started";case "token"->"message";case "done"->"completed";default->value.type();};
                                return event(type,value.content(),data,turn);
                            }).filter(value->!"started".equals(value.type())))
                        .takeUntilOther(reactor.core.publisher.Mono.delay(java.time.Duration.ofSeconds(120))
                                .flatMap(ignored->reactor.core.publisher.Mono.error(new java.util.concurrent.TimeoutException())))
                        .onErrorResume(error -> {
                            conversations.stop(turn,"FAILED");
                            return Flux.just(event("error","本轮未完成，请查询状态",null,turn));
                        })
                        .contextWrite(context->context.put(com.zzp.aiagent.conversation.TurnExecutionContext.KEY,execution));
                },
                turn->reactor.core.publisher.Mono.fromRunnable(()->conversations.stop(turn,"INTERRUPTED")).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()),
                (turn,error)->reactor.core.publisher.Mono.fromRunnable(()->conversations.stop(turn,"FAILED")).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()),
                turn->reactor.core.publisher.Mono.fromRunnable(()->conversations.stop(turn,"CANCELLED")).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
                .contextWrite(context->context.put(com.zzp.aiagent.security.UserExecutionContext.KEY,identity));
    }
    public Flux<StreamEventVO> chatStream(ChatRequest request){return chatStream(request,null);}

    private StreamEventVO event(String type,String content,Object data,com.zzp.aiagent.conversation.ConversationStore.Turn turn){
        String id=turn.conversationId().toString();
        return new StreamEventVO(type,id,content,data,id,turn.id().toString(),java.time.Instant.now().toString());
    }
    private String hash(ChatRequest request){
        try {
            // Conversation ownership is checked separately; null-id retries resolve through the accepted key.
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(json.writeValueAsBytes(withChatId(request,null))));
        } catch(Exception failure){throw new IllegalStateException("Cannot hash request",failure);}
    }

    private void validateReferences(ChatRequest request,com.zzp.aiagent.security.VerifiedIdentity identity) {
        var ids=request.referencePictureIds();
        if(ids==null || ids.isEmpty()) return;
        com.zzp.aiagent.common.ThrowUtils.throwIf(ids.stream().anyMatch(id -> id==null || id<=0),
                com.zzp.aiagent.exception.ErrorCode.PARAMS_ERROR);
        var unique=ids.stream().distinct().toList();
        var allowed=pictures.findByIds(unique).stream()
                .map(com.zzp.aiagent.model.entity.GalleryPicture::id).collect(java.util.stream.Collectors.toSet());
        com.zzp.aiagent.common.ThrowUtils.throwIf(!allowed.containsAll(unique),
                com.zzp.aiagent.exception.ErrorCode.RESOURCE_NOT_FOUND);
    }
    private static ChatRequest withChatId(ChatRequest r,String key) {
        return new ChatRequest(r.message(),key,r.generationMode(),r.imageBase64(),r.imageUrl(),r.mode(),
                r.referencePictureIds(),r.useGalleryRag(),r.referenceMode(),r.styleTemplateCode(),r.saveGeneratedToGallery());
    }
    private static ChatResponseVO externalResponse(ChatResponseVO r,com.zzp.aiagent.conversation.ConversationStore.Turn turn) {
        return new ChatResponseVO(turn.conversationId().toString(),r.type(),r.message(),r.imageUrl(),r.imageBase64(),turn.id().toString());
    }
}
