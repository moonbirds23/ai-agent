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
@Tag(name = "AI对话", description = "云图库AI图片生成对话接口")
public class ChatController {

    private final ChatService chatService;
    private final com.zzp.aiagent.repository.GalleryPictureRepository pictures;
    private final com.zzp.aiagent.conversation.ConversationStore conversations;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    private final com.zzp.aiagent.usage.UsageTurnTransaction usageTurns;
    private final com.zzp.aiagent.usage.UsageReservationService usageReservations;
    private final com.zzp.aiagent.usage.admission.UsageAdmissionService usageAdmission;
    private final com.zzp.aiagent.usage.UsageProperties usageProperties;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.zzp.aiagent.core.CoreContentSafetyClient contentSafety;

    /** Compatibility constructor retained for isolated controller tests. */
    public ChatController(ChatService chatService, com.zzp.aiagent.repository.GalleryPictureRepository pictures,
                          com.zzp.aiagent.conversation.ConversationStore conversations,
                          com.fasterxml.jackson.databind.ObjectMapper json) {
        this(chatService, pictures, conversations, json, null, null, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ChatController(ChatService chatService, com.zzp.aiagent.repository.GalleryPictureRepository pictures,
                          com.zzp.aiagent.conversation.ConversationStore conversations,
                          com.fasterxml.jackson.databind.ObjectMapper json,
                          com.zzp.aiagent.usage.UsageTurnTransaction usageTurns,
                          com.zzp.aiagent.usage.UsageReservationService usageReservations,
                          com.zzp.aiagent.usage.admission.UsageAdmissionService usageAdmission,
                          com.zzp.aiagent.usage.UsageProperties usageProperties) {
        this.chatService=chatService;this.pictures=pictures;this.conversations=conversations;this.json=json;
        this.usageTurns=usageTurns;this.usageReservations=usageReservations;this.usageAdmission=usageAdmission;
        this.usageProperties=usageProperties;
    }

    @PostMapping
    @Operation(summary = "非流式对话", description = "发送消息并等待完整结构化回复")
    public BaseResponse<ChatResponseVO> chat(@Valid @RequestBody ChatRequest request,
            @org.springframework.web.bind.annotation.RequestHeader(value="X-Idempotency-Key",required=false) String requestKey) {
        var identity = com.zzp.aiagent.security.VerifiedIdentity.current();
        try(var scope=com.zzp.aiagent.security.UserExecutionContext.open(identity)) {
            validateReferences(request,identity);
            String acceptedKey=requestKey==null?UUID.randomUUID().toString():requestKey;
            String requestHash=hash(request);
            var replay=conversations.replay(request.chatId(),acceptedKey,requestHash);
            if(replay.isPresent())return ResultUtils.success(replay.get().result());
            requireSafeText(request,acceptedKey);
            var accepted=beginUsage(request,acceptedKey,requestHash,identity.userId());
            var turn=accepted.turn();
            if(turn.result()!=null){release(accepted.lease());return ResultUtils.success(turn.result());}
            var execution=turn.execution();
            execution.put("usage.hasReferences",request.referencePictureIds()!=null && !request.referencePictureIds().isEmpty());
            var providerAccepted=new java.util.concurrent.atomic.AtomicBoolean(false);
            var providerSucceeded=new java.util.concurrent.atomic.AtomicBoolean(false);
            var usageSettled=new java.util.concurrent.atomic.AtomicBoolean(false);
            try {
                var result=reactor.core.publisher.Mono.fromCallable(()->{
                    try(var user=com.zzp.aiagent.security.UserExecutionContext.open(identity);
                        var current=com.zzp.aiagent.conversation.TurnExecutionContext.open(execution)) {
                        com.zzp.aiagent.security.UserExecutionContext.requireFreshUserId();
                        if(accepted.reservation()!=null){usageReservations.markAccepted(accepted.reservation());providerAccepted.set(true);}
                        var value=externalResponse(chatService.chat(withChatId(request,turn.key()),turn.key()),turn);
                        if(accepted.reservation()!=null){usageReservations.markSucceeded(accepted.reservation());providerSucceeded.set(true);usageReservations.settle(accepted.reservation(),null,null,null,true);usageSettled.set(true);}
                        conversations.complete(turn,execution,value);
                        return value;
                    }
                }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()).timeout(java.time.Duration.ofSeconds(120)).block();
                return ResultUtils.success(result);
            } catch(RuntimeException failed){handleUsageFailure(accepted.reservation(),failed,providerAccepted.get(),providerSucceeded.get(),usageSettled.get());conversations.stop(turn,"FAILED");throw failed;}
            finally { release(accepted.lease()); }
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
        return Flux.defer(() -> {
            Accepted accepted;
            try(var scope=com.zzp.aiagent.security.UserExecutionContext.open(identity)) {
                String requestHash=hash(request);
                var replay=conversations.replay(request.chatId(),acceptedKey,requestHash);
                if(replay.isPresent())return Flux.just(event("started",null,null,replay.get()),event("completed",null,replay.get().result(),replay.get()));
                try {
                    requireSafeText(request,acceptedKey);
                    accepted=beginUsage(request,acceptedKey,requestHash,identity.userId());
                } catch(com.zzp.aiagent.exception.BusinessException rejected) {
                    Object details=rejected instanceof com.zzp.aiagent.usage.UsageLimitException limited?limited.details():null;
                    return Flux.just(preflightEvent("started",null,null,request),preflightEvent("error",rejected.getMessage(),details,request));
                }
            }
            var turn=accepted.turn();var execution=turn.execution();
            if(turn.result()!=null){
                release(accepted.lease());
                return Flux.just(event("started",null,null,turn),event("completed",null,turn.result(),turn));
            }
            execution.put("usage.hasReferences",request.referencePictureIds()!=null && !request.referencePictureIds().isEmpty());
            var providerAccepted=new java.util.concurrent.atomic.AtomicBoolean(false);
            var providerSucceeded=new java.util.concurrent.atomic.AtomicBoolean(false);
            var usageSettled=new java.util.concurrent.atomic.AtomicBoolean(false);
            // Retain a bounded but realistic token window because the detached provider may emit
            // synchronously before the HTTP observer is attached.
            reactor.core.publisher.Sinks.Many<StreamEventVO> output=reactor.core.publisher.Sinks.many().replay().limit(4096);
            output.tryEmitNext(event("started",null,null,turn));
            Flux.defer(()->{
                        com.zzp.aiagent.security.UserExecutionContext.requireFreshUserId();
                        if(accepted.reservation()!=null){usageReservations.markAccepted(accepted.reservation());providerAccepted.set(true);}
                        return chatService.chatStream(withChatId(request,turn.key()),turn.key());
                    })
                    .publishOn(reactor.core.scheduler.Schedulers.boundedElastic(),1)
                    .takeUntilOther(reactor.core.publisher.Mono.delay(java.time.Duration.ofSeconds(120))
                            .flatMap(ignored->reactor.core.publisher.Mono.error(new java.util.concurrent.TimeoutException())))
                    .doOnNext(value->{
                        try(var user=com.zzp.aiagent.security.UserExecutionContext.open(identity);
                            var current=com.zzp.aiagent.conversation.TurnExecutionContext.open(execution)) {
                            com.zzp.aiagent.security.UserExecutionContext.requireUserId();
                            Object data=value.data();
                            if(data instanceof ChatResponseVO response)data=externalResponse(response,turn);
                            if("done".equals(value.type())){
                                if(accepted.reservation()!=null){usageReservations.markSucceeded(accepted.reservation());providerSucceeded.set(true);usageReservations.settle(accepted.reservation(),null,null,null,true);usageSettled.set(true);}
                                conversations.complete(turn,execution,(ChatResponseVO)data);
                            }
                            String type=switch(value.type()){case "chatId"->"started";case "token"->"message";case "done"->"completed";default->value.type();};
                            if(!"started".equals(type))output.tryEmitNext(event(type,value.content(),data,turn));
                        }
                    })
                    .doOnError(error->{
                        try(var user=com.zzp.aiagent.security.UserExecutionContext.open(identity)){
                            handleUsageFailure(accepted.reservation(),error,providerAccepted.get(),providerSucceeded.get(),usageSettled.get());conversations.stop(turn,"FAILED");
                            String message=error instanceof com.zzp.aiagent.exception.BusinessException business?business.getMessage():"本轮未完成，请查询状态";
                            output.tryEmitNext(event("error",message,null,turn));
                        }
                    })
                    .doFinally(signal->{release(accepted.lease());output.tryEmitComplete();})
                    .contextWrite(context->context.put(com.zzp.aiagent.security.UserExecutionContext.KEY,identity)
                            .put(com.zzp.aiagent.conversation.TurnExecutionContext.KEY,execution))
                    .subscribe(ignored->{},ignored->{});
            // Cancelling this observer does not cancel the accepted provider execution above.
            return output.asFlux();
        });
    }
    public Flux<StreamEventVO> chatStream(ChatRequest request){return chatStream(request,null);}

    private StreamEventVO event(String type,String content,Object data,com.zzp.aiagent.conversation.ConversationStore.Turn turn){
        String id=turn.conversationId().toString();
        return new StreamEventVO(type,id,content,data,id,turn.id().toString(),java.time.Instant.now().toString());
    }
    private StreamEventVO preflightEvent(String type,String content,Object data,ChatRequest request){
        return new StreamEventVO(type,request.chatId(),content,data,request.chatId(),null,java.time.Instant.now().toString());
    }
    private void requireSafeText(ChatRequest request,String requestKey){
        String text=request.message()==null?"":request.message();
        if(java.util.List.of("暴力","色情","政治敏感").stream().anyMatch(text::contains))
            throw new com.zzp.aiagent.exception.BusinessException(com.zzp.aiagent.exception.ErrorCode.CONTENT_BLOCKED);
        if(contentSafety!=null) contentSafety.requireSafeText(request.message(),"request:"+requestKey,"ai-text:"+requestKey);
    }

    private record Accepted(com.zzp.aiagent.conversation.ConversationStore.Turn turn,
                            com.zzp.aiagent.usage.UsageReservation reservation,
                            com.zzp.aiagent.usage.admission.AdmissionLease lease) {}
    private Accepted beginUsage(ChatRequest request,String key,String requestHash,long userId){
        if(usageTurns==null)return new Accepted(conversations.begin(request.chatId(),key,requestHash),null,null);
        var action=com.zzp.aiagent.usage.UsageAction.from(request);var policy=usageProperties.policy(action);
        var lease=usageAdmission.acquire(new com.zzp.aiagent.usage.admission.AdmissionRequest(userId,action,
                policy.getProvider(),policy.getModel(),key,true));
        if(!lease.allowed()){
            var code=lease.decision()==com.zzp.aiagent.usage.admission.AdmissionDecision.DEPENDENCY_UNAVAILABLE
                    ?com.zzp.aiagent.exception.ErrorCode.DEPENDENCY_UNAVAILABLE
                    :lease.decision()==com.zzp.aiagent.usage.admission.AdmissionDecision.DISABLED
                    ?com.zzp.aiagent.exception.ErrorCode.QUOTA_EXCEEDED:com.zzp.aiagent.exception.ErrorCode.CONCURRENCY_LIMITED;
            java.time.Instant retry=lease.retryAtMillis()>0?java.time.Instant.ofEpochMilli(lease.retryAtMillis()):null;
            throw new com.zzp.aiagent.usage.UsageLimitException(code,lease.decision().name(),retry!=null,retry,false,
                    "AI 请求暂未获准，请按提示稍后重试");
        }
        try {var value=usageTurns.begin(request.chatId(),key,requestHash,action);return new Accepted(value.turn(),value.reservation(),lease);}
        catch(RuntimeException failure){usageAdmission.release(lease);throw failure;}
    }
    private void handleUsageFailure(com.zzp.aiagent.usage.UsageReservation reservation,Throwable error,boolean providerAccepted,
                                    boolean providerSucceeded,boolean usageSettled){
        if(reservation==null)return;
        if(usageSettled || providerSucceeded)return;
        if(!providerAccepted){usageReservations.markFailed(reservation);usageReservations.release(reservation,"PROVIDER_NOT_SENT");return;}
        if(error instanceof java.util.concurrent.TimeoutException || error.getCause() instanceof java.util.concurrent.TimeoutException){
            usageReservations.markUnknown(reservation,"PROVIDER_RESULT_UNKNOWN");return;
        }
        if(error instanceof com.zzp.aiagent.exception.BusinessException business && java.util.Set.of(
                com.zzp.aiagent.exception.ErrorCode.IMAGE_PROVIDER_REJECTED.getCode(),
                com.zzp.aiagent.exception.ErrorCode.IMAGE_PROVIDER_AUTH_FAILED.getCode(),
                com.zzp.aiagent.exception.ErrorCode.IMAGE_PROVIDER_RATE_LIMITED.getCode(),
                com.zzp.aiagent.exception.ErrorCode.IMAGE_PROVIDER_FAILED.getCode()).contains(business.getCode())){
            usageReservations.markFailed(reservation);usageReservations.release(reservation,"PROVIDER_REJECTED_UNBILLED");return;
        }
        usageReservations.markUnknown(reservation,"PROVIDER_OUTCOME_UNPROVEN");
    }
    private void release(com.zzp.aiagent.usage.admission.AdmissionLease lease){if(usageAdmission!=null)usageAdmission.release(lease);}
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
                r.referencePictureIds(),r.useGalleryRag(),r.referenceMode(),r.styleTemplateCode(),r.saveGeneratedToGallery(),
                r.referenceBindings(),r.generationMethod());
    }
    private static ChatResponseVO externalResponse(ChatResponseVO r,com.zzp.aiagent.conversation.ConversationStore.Turn turn) {
        return new ChatResponseVO(turn.conversationId().toString(),r.type(),r.message(),r.imageUrl(),r.imageBase64(),turn.id().toString(),r.pictureId(),r.savedToGallery());
    }
}
