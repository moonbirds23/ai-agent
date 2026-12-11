package com.zzp.aiagent.advisor;

import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.List;

@Slf4j
public class ExceptionGuardAdvisor implements CallAdvisor, StreamAdvisor {

    public static final String ERROR_CODE_CONTEXT_KEY = ExceptionGuardAdvisor.class.getName() + ".errorCode";

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        try {
            return chain.nextCall(request);
        } catch (BusinessException e) {
            log.warn("[ExceptionGuard] 业务异常 code={}", e.getCode());
            return friendlyResponse(e.getMessage(), errorCode(e.getCode()));
        } catch (Exception e) {
            log.error("[ExceptionGuard] 未知异常", e);
            ErrorCode code = classify(e);
            return friendlyResponse(code.getMessage(), code);
        }
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        return Flux.defer(() -> chain.nextStream(request)
                .onErrorResume(BusinessException.class, e -> {
                    log.warn("[ExceptionGuard-Stream] 业务异常 code={}", e.getCode());
                    return Flux.just(friendlyResponse(e.getMessage(), errorCode(e.getCode())));
                })
                .onErrorResume(e -> {
                    log.error("[ExceptionGuard-Stream] 未知异常", e);
                    ErrorCode code = classify(e);
                    return Flux.just(friendlyResponse(code.getMessage(), code));
                }));
    }

    private ChatClientResponse friendlyResponse(String message, ErrorCode code) {
        ChatResponse chatResponse = new ChatResponse(
                List.of(new Generation(new AssistantMessage(message))));
        HashMap<String, Object> context = new HashMap<>();
        context.put(ERROR_CODE_CONTEXT_KEY, code.name());
        return ChatClientResponse.builder()
                .chatResponse(chatResponse)
                .context(context)
                .build();
    }

    public static BusinessException guardedFailure(ChatClientResponse response) {
        if (response == null || response.context() == null) return null;
        Object marker = response.context().get(ERROR_CODE_CONTEXT_KEY);
        if (!(marker instanceof String name)) return null;
        ErrorCode code;
        try { code = ErrorCode.valueOf(name); }
        catch (IllegalArgumentException invalid) { code = ErrorCode.SYSTEM_ERROR; }
        String message = response.chatResponse() != null && response.chatResponse().getResult() != null
                ? response.chatResponse().getResult().getOutput().getText() : code.getMessage();
        return new BusinessException(code, message == null || message.isBlank() ? code.getMessage() : message);
    }

    private static ErrorCode classify(Throwable failure) {
        String text = (failure.getClass().getName() + " " + failure.getMessage()).toLowerCase(java.util.Locale.ROOT);
        if (text.contains("401") || text.contains("unauthorized") || text.contains("api key")) return ErrorCode.AI_AUTH_FAILED;
        if (text.contains("429") || text.contains("too many requests")) return ErrorCode.AI_RATE_LIMIT;
        if (text.contains("timeout") || text.contains("timed out")) return ErrorCode.AI_TIMEOUT;
        if (text.contains("503") || text.contains("service unavailable")) return ErrorCode.AI_MODEL_UNAVAILABLE;
        return ErrorCode.SYSTEM_ERROR;
    }

    private static ErrorCode errorCode(int code) {
        for (ErrorCode value : ErrorCode.values()) if (value.getCode() == code) return value;
        return ErrorCode.SYSTEM_ERROR;
    }

    @Override
    public String getName() {
        return "ExceptionGuard";
    }

    @Override
    public int getOrder() {
        return Integer.MIN_VALUE;
    }
}
