package com.zzp.aiagent.usage;

import com.zzp.aiagent.model.entity.GalleryPicture;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Opens a paid reservation for the paid flows that start outside an accepted chat turn: standalone
 * semantic search, standalone picture analysis (endpoint, core auto-analysis, gallery save) and
 * reindex.
 *
 * <p>Ordered outermost on purpose. The reservation, the accepted turn and the ledger must commit
 * independently of the surrounding business transaction (for example
 * {@code PictureAiProfileServiceImpl.analyze} is transactional): a business rollback must not erase
 * the accounting of a provider call that really happened.
 *
 * <p>Inside an accepted turn nothing is reserved here - {@link UsageStandaloneActionService}
 * delegates to the caller and the turn-scoped accounting stays in charge.
 */
@Aspect
@Component
@Profile("!test")
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
@Slf4j
public class UsageStandalonePaidActionAspect {
    /** Same idempotency header convention as ChatController / ExternalImageController. */
    public static final String IDEMPOTENCY_HEADER = "X-Idempotency-Key";
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 80;

    private final UsageStandaloneActionService standalone;

    @Around("execution(public * com.zzp.aiagent.service.impl.HybridGalleryRetrieverImpl.retrieve(..))")
    public Object semanticSearch(ProceedingJoinPoint call) {
        return standalone.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, requestKey(UsageAction.GALLERY_SEMANTIC_SEARCH),
                fingerprint("retrieve", call.getArgs()[0]), () -> proceed(call));
    }

    @Around("execution(public * com.zzp.aiagent.service.impl.PictureAiProfileServiceImpl.analyze(..))")
    public Object analyze(ProceedingJoinPoint call) {
        return standalone.execute(UsageAction.IMAGE_ANALYSIS, requestKey(UsageAction.IMAGE_ANALYSIS),
                fingerprint("analyze", call.getArgs()[0]), () -> proceed(call));
    }

    @Around("execution(public * com.zzp.aiagent.service.impl.PictureAiProfileServiceImpl.analyzeDirect(..))")
    public Object analyzeDirect(ProceedingJoinPoint call) {
        Object[] args = call.getArgs();
        GalleryPicture picture = (GalleryPicture) args[0];
        return standalone.execute(UsageAction.IMAGE_ANALYSIS, requestKey(UsageAction.IMAGE_ANALYSIS),
                fingerprint("analyzeDirect", pictureId(picture) + ":" + contentType(args[2]) + ":" + bytes(args[1])),
                () -> proceed(call));
    }

    @Around("execution(public * com.zzp.aiagent.service.impl.PictureAiProfileServiceImpl.analyzeDirectWithBase64(..))")
    public Object analyzeDirectWithBase64(ProceedingJoinPoint call) {
        Object[] args = call.getArgs();
        GalleryPicture picture = (GalleryPicture) args[0];
        return standalone.execute(UsageAction.IMAGE_ANALYSIS, requestKey(UsageAction.IMAGE_ANALYSIS),
                fingerprint("analyzeDirectWithBase64", pictureId(picture) + ":" + contentType(args[2]) + ":" + args[1]),
                () -> proceed(call));
    }

    @Around("execution(public * com.zzp.aiagent.service.impl.PictureAiProfileServiceImpl.index(..))")
    public Object index(ProceedingJoinPoint call) {
        return standalone.execute(UsageAction.IMAGE_ANALYSIS, requestKey(UsageAction.IMAGE_ANALYSIS),
                fingerprint("index", call.getArgs()[0]), () -> proceed(call));
    }

    /**
     * A caller supplied idempotency key turns the request into an exactly-once execution; without
     * one every invocation is its own paid execution and gets a fresh key.
     */
    private static String requestKey(UsageAction action) {
        String supplied = header(IDEMPOTENCY_HEADER);
        String suffix;
        if (supplied == null || supplied.isBlank()) {
            suffix = "auto:" + UUID.randomUUID();
        } else {
            String trimmed = supplied.trim();
            suffix = trim(trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH ? digest(trimmed) : trimmed);
        }
        return UsageStandaloneTurnStore.REQUEST_KEY_PREFIX + action.name() + ":" + suffix;
    }

    private static String trim(String value) {
        String safe = value.replaceAll("[^A-Za-z0-9._:-]", "_");
        return safe.length() > MAX_IDEMPOTENCY_KEY_LENGTH ? safe.substring(0, MAX_IDEMPOTENCY_KEY_LENGTH) : safe;
    }

    private static String header(String name) {
        var attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servlet) return servlet.getRequest().getHeader(name);
        return null;
    }

    /** Stable digest of the request identity: the same key with different content is a conflict. */
    private static String fingerprint(String operation, Object value) {
        return digest(operation + "|" + value);
    }

    private static String pictureId(GalleryPicture picture) {
        return picture == null || picture.id() == null ? "null" : String.valueOf(picture.id());
    }

    private static String contentType(Object value) {
        return value == null ? "null" : String.valueOf(value);
    }

    private static String bytes(Object value) {
        if (!(value instanceof byte[] data)) return "null";
        return data.length + ":" + Arrays.hashCode(data);
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static Object proceed(ProceedingJoinPoint call) {
        try {
            return call.proceed();
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new RuntimeException(failure);
        }
    }
}
