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
    private final com.zzp.aiagent.security.CoreIdentityClient identityClient;
    private final com.zzp.aiagent.repository.GalleryPictureRepository pictures;

    @PostMapping
    @Operation(summary = "非流式对话", description = "发送消息并等待完整结构化回复")
    public BaseResponse<ChatResponseVO> chat(@Valid @RequestBody ChatRequest request) {
        // @Valid校验失败会抛MethodArgumentNotValidException → Spring默认返回400(非200+BaseResponse)
        // 如需统一返回格式，需在GlobalExceptionHandler中显式拦截该异常
        var identity = com.zzp.aiagent.security.VerifiedIdentity.current();
        validateReferences(request,identity);
        String chatId = com.zzp.aiagent.security.ConversationKeys.external(request.chatId());
        String key = com.zzp.aiagent.security.ConversationKeys.owned(identity.userId(), chatId);
        var result = chatService.chat(withChatId(request,key), key);
        identityClient.verify(identity.token());
        return ResultUtils.success(externalResponse(result,chatId));
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "流式对话(SSE)", description = "SSE流式推送，首事件为chatId，中间为token，结尾为done")
    // SSE是持续连接，无法用BaseResponse包装：首条data:发出后HTTP首部已定，错误通过流内StreamEventVO(type="error")传递
    public Flux<StreamEventVO> chatStream(@Valid @RequestBody ChatRequest request) {
        var identity = com.zzp.aiagent.security.VerifiedIdentity.current();
        validateReferences(request,identity);
        String chatId = com.zzp.aiagent.security.ConversationKeys.external(request.chatId());
        String key = com.zzp.aiagent.security.ConversationKeys.owned(identity.userId(), chatId);
        return Flux.defer(() -> {
            identityClient.verify(identity.token());
            return chatService.chatStream(withChatId(request,key), key);
        }).map(event -> {
            identityClient.verify(identity.token());
            Object data = event.data() instanceof ChatResponseVO result ? externalResponse(result,chatId) : event.data();
            return new StreamEventVO(event.type(),event.chatId()==null ? null : chatId,event.content(),data);
        }).onErrorResume(com.zzp.aiagent.security.LoginFailure.class,
                failure -> Flux.just(StreamEventVO.error(failure.getMessage())))
                .contextWrite(context -> context.put(com.zzp.aiagent.security.UserExecutionContext.KEY,identity));
    }

    private void validateReferences(ChatRequest request,com.zzp.aiagent.security.VerifiedIdentity identity) {
        var ids=request.referencePictureIds();
        if(ids==null || ids.isEmpty()) return;
        com.zzp.aiagent.common.ThrowUtils.throwIf(ids.stream().anyMatch(id -> id==null || id<=0),
                com.zzp.aiagent.exception.ErrorCode.PARAMS_ERROR);
        var unique=ids.stream().distinct().toList();
        var allowed=pictures.findByIds(unique).stream()
                .filter(p -> java.util.Objects.equals(p.userId(),identity.userId()))
                .map(com.zzp.aiagent.model.entity.GalleryPicture::id).collect(java.util.stream.Collectors.toSet());
        com.zzp.aiagent.common.ThrowUtils.throwIf(!allowed.containsAll(unique),
                com.zzp.aiagent.exception.ErrorCode.RESOURCE_NOT_FOUND);
    }
    private static ChatRequest withChatId(ChatRequest r,String key) {
        return new ChatRequest(r.message(),key,r.generationMode(),r.imageBase64(),r.imageUrl(),r.mode(),
                r.referencePictureIds(),r.useGalleryRag(),r.referenceMode(),r.styleTemplateCode(),r.saveGeneratedToGallery());
    }
    private static ChatResponseVO externalResponse(ChatResponseVO r,String id) {
        return new ChatResponseVO(id,r.type(),r.message(),r.imageUrl(),r.imageBase64());
    }
}
