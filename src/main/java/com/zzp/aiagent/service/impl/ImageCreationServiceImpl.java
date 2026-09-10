package com.zzp.aiagent.service.impl;

import com.zzp.aiagent.api.tokenhub.ReferenceImageNormalizer;
import com.zzp.aiagent.common.ThrowUtils;
import com.zzp.aiagent.conversation.TurnExecutionContext;
import com.zzp.aiagent.core.CoreContentSafetyClient;
import com.zzp.aiagent.core.CorePictureClient;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.chat.ChatRequest;
import com.zzp.aiagent.model.dto.chat.ReferenceBinding;
import com.zzp.aiagent.model.dto.image.ImageGenerationResult;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.service.ImageCreationService;
import com.zzp.aiagent.service.PictureAiProfileService;
import com.zzp.aiagent.service.ReferenceImageProvider;
import com.zzp.aiagent.usage.UsageAction;
import com.zzp.aiagent.usage.UsageSecondaryActionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@link ImageCreationService} 默认实现（Stage G4.4）。
 *
 * <p>只编排「已由 core 授权、已通过审核、已预占额度」的显式参考生图，不做模式判断、
 * 不解析会话历史，也不改写文生图链路。
 *
 * <p>失败语义：
 * <ul>
 *   <li>feature flag 关闭：稳定错误码 {@link ErrorCode#AI_MODEL_UNAVAILABLE}，不触碰任何依赖；</li>
 *   <li>参数/参考图非法：{@code PARAMS_ERROR} / {@code IMAGE_FORMAT_INVALID} / {@code IMAGE_TOO_LARGE}；</li>
 *   <li>越权或失效：{@code RESOURCE_NOT_FOUND}，整批失败且不向供应商发送任何图片；</li>
 *   <li>prompt 被拒：{@code CONTENT_BLOCKED} / {@code CONTENT_REVIEW_REQUIRED} / {@code SAFETY_SERVICE_UNAVAILABLE}；</li>
 *   <li>额度不足或准入异常：{@code QUOTA_EXCEEDED} / {@code CONCURRENCY_LIMITED} / {@code DEPENDENCY_UNAVAILABLE}，
 *       供应商不会被调用。</li>
 * </ul>
 */
@Service
@Profile("!test")
@Slf4j
public class ImageCreationServiceImpl implements ImageCreationService {

    /** 来源供应商标记，写入 core generated 的 provenance。 */
    static final String PROVIDER_TAG = "TOKENHUB";
    static final String DEFAULT_DIMENSIONS = "1024x1024";
    static final String DEFAULT_MODEL = "hy-image-v3";
    private static final int NAME_MAX_LENGTH = 60;
    private static final Set<String> ALLOWED_GENERATION_METHODS = Set.of(
            ChatRequest.GENERATION_METHOD_AUTO, ChatRequest.GENERATION_METHOD_REFERENCE_IMAGE);

    private final CorePictureClient pictures;
    private final CoreContentSafetyClient safety;
    private final ReferenceImageProvider referenceProvider;
    private final UsageSecondaryActionService usage;
    private final PictureAiProfileService profiles;
    private final boolean enabled;
    private final String footnote;

    public ImageCreationServiceImpl(
            CorePictureClient pictures,
            CoreContentSafetyClient safety,
            ReferenceImageProvider referenceProvider,
            UsageSecondaryActionService usage,
            PictureAiProfileService profiles,
            @Value("${REFERENCE_IMAGE_FEATURE_ENABLED:false}") boolean enabled,
            @Value("${REFERENCE_IMAGE_FOOTNOTE:}") String footnote) {
        this.pictures = pictures;
        this.safety = safety;
        this.referenceProvider = referenceProvider;
        this.usage = usage;
        this.profiles = profiles;
        this.enabled = enabled;
        this.footnote = footnote == null ? "" : footnote.trim();
    }

    @Override
    public boolean isReferenceImageEnabled() {
        return enabled;
    }

    @Override
    public ImageCreationResult create(ImageCreationCommand command) {
        // G4.6：关闭 feature flag 时整体 fail-closed，不读参考图、不审核、不预占、不调用供应商。
        if (!enabled) {
            throw new BusinessException(ErrorCode.AI_MODEL_UNAVAILABLE, "参考生图未开放");
        }
        ThrowUtils.throwIf(command == null, ErrorCode.PARAMS_ERROR, "参考生图请求不能为空");
        ThrowUtils.throwIf(command.idempotencyKey() == null || command.idempotencyKey().isBlank(),
                ErrorCode.PARAMS_ERROR, "参考生图必须携带幂等键");

        // 1. 入参校验：ID 集合、1~3 张、去重、role 白名单、generationMethod 白名单。
        String generationMethod = resolveGenerationMethod(command.generationMethod());
        List<ReferenceBinding> bindings = ReferenceBinding.validate(
                command.referencePictureIds(), command.referenceBindings());
        ThrowUtils.throwIf(bindings.isEmpty(),
                ErrorCode.PARAMS_ERROR, "参考生图必须提供 1~" + ReferenceBinding.MAX_REFERENCES + " 张参考图");
        String prompt = command.prompt() == null ? "" : command.prompt().trim();
        ThrowUtils.throwIf(prompt.isEmpty(), ErrorCode.PARAMS_ERROR, "参考生图 prompt 不能为空");
        String dimensions = command.dimensions() == null || command.dimensions().isBlank()
                ? DEFAULT_DIMENSIONS : command.dimensions().trim();
        List<Long> referenceIds = bindings.stream().map(ReferenceBinding::pictureId).toList();

        // 2. 多图授权终审：任何一张无权/失效整批失败，绝不向供应商发送任何图片。
        List<GalleryPicture> authorized = pictures.authorize(referenceIds);
        Set<Long> authorizedIds = authorized == null ? Set.of() : authorized.stream()
                .filter(Objects::nonNull)
                .map(GalleryPicture::id)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (!authorizedIds.containsAll(referenceIds)) {
            log.warn("[ReferenceImage] 参考图授权终审未通过 requested={} authorized={}",
                    referenceIds.size(), authorizedIds.size());
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "参考图不存在或不可访问");
        }

        // 3. prompt 文本审核：BLOCK/REVIEW/ERROR 均在调用供应商之前终止。
        safety.requireSafeText(prompt, command.turnId(), "reference-image:" + command.idempotencyKey());

        // 4. 下载 + 归一化：格式/体积/尺寸异常在这里终止，不消耗额度、不产生供应商调用。
        List<ReferenceImageProvider.ReferenceImageInput> references = normalizeReferences(bindings);

        // 5. 额度预占（REFERENCE_TO_IMAGE 二次预占）+ 供应商调用。预占失败/Redis 异常时不会调用供应商。
        ReferenceImageProvider.ReferenceImageRequest providerRequest =
                new ReferenceImageProvider.ReferenceImageRequest(prompt, dimensions, references, footnote);
        ImageGenerationResult generated = usage.execute(UsageAction.REFERENCE_TO_IMAGE,
                () -> referenceProvider.generate(providerRequest));

        // 6. AI 标识 + 幂等保存：失败不产生第二张业务记录（core 按同一幂等键去重）。
        ImageCreationResult result = persist(command, prompt, references, generated);

        log.info("[ReferenceImage] 参考生图完成 pictureId={} referenceCount={} model={}",
                result.pictureId(), result.referenceCount(), result.model());
        return result;
    }

    private static String resolveGenerationMethod(String method) {
        String normalized = method == null || method.isBlank()
                ? ChatRequest.GENERATION_METHOD_AUTO : method.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_GENERATION_METHODS.contains(normalized)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "不支持的 generationMethod: " + method);
        }
        return normalized;
    }

    /**
     * 逐张下载参考图字节并归一化。任何一张失败即整批失败，且此时尚未调用额度与供应商。
     */
    private List<ReferenceImageProvider.ReferenceImageInput> normalizeReferences(List<ReferenceBinding> bindings) {
        List<ReferenceImageNormalizer.RawReferenceImage> raw = new ArrayList<>(bindings.size());
        for (ReferenceBinding binding : bindings) {
            byte[] bytes = pictures.content(binding.pictureId());
            raw.add(new ReferenceImageNormalizer.RawReferenceImage(binding.pictureId(), binding.role(), bytes));
        }
        return ReferenceImageNormalizer.normalize(raw);
    }

    /**
     * 结果保存：平台补 AI 标识（供应商未回传合规标识字段时以 metadata 记录来源），
     * 再以 turn 级幂等键保存到 core generated。
     */
    private ImageCreationResult persist(ImageCreationCommand command, String prompt,
                                        List<ReferenceImageProvider.ReferenceImageInput> references,
                                        ImageGenerationResult generated) {
        ThrowUtils.throwIf(generated == null || generated.imageBase64() == null
                        || generated.imageBase64().isBlank(),
                ErrorCode.IMAGE_GENERATION_FAILED, "参考生图结果为空，未保存");
        if (generated.imageUrl() != null && !generated.imageUrl().isBlank()) {
            // 供应商临时地址只允许在 provider 内部即时下载使用，绝不进入平台字段。
            log.warn("[ReferenceImage] 忽略结果中的临时地址，只保存字节");
        }
        byte[] bytes = decodeResult(generated.imageBase64());
        String mediaType = resolveMediaType(generated, bytes);
        String model = metadataValue(generated, "model", DEFAULT_MODEL);

        Map<String, String> provenance = new LinkedHashMap<>();
        provenance.put("provider", PROVIDER_TAG);
        provenance.put("model", model);
        provenance.put("turnId", command.turnId());
        String conversationId = currentConversationId();
        if (conversationId != null) {
            provenance.put("conversationId", conversationId);
        }

        GalleryPicture saved = pictures.upload(bytes, mediaType, buildName(prompt, references.size()),
                true, command.idempotencyKey(), provenance);
        ThrowUtils.throwIf(saved == null || saved.id() == null,
                ErrorCode.IMAGE_GENERATION_FAILED, "参考生图保存失败");

        // 与文生图保存保持一致：画像/向量索引失败不影响已保存的图片。
        indexAfterSave(saved, bytes, mediaType);

        Map<String, Object> metadata = new LinkedHashMap<>();
        if (generated.metadata() != null) {
            metadata.putAll(generated.metadata());
        }
        metadata.put("aiGenerated", true);
        metadata.put("aigcDisclosure", footnote.isBlank() ? "PLATFORM_METADATA" : "PROVIDER_FOOTNOTE");
        metadata.put("provider", PROVIDER_TAG);
        metadata.put("model", model);
        metadata.put("referenceCount", references.size());
        metadata.put("referenceRoles", references.stream()
                .map(ReferenceImageProvider.ReferenceImageInput::role)
                .collect(Collectors.joining(",")));
        metadata.put("referencePictureIds", references.stream()
                .map(ReferenceImageProvider.ReferenceImageInput::pictureId)
                .map(String::valueOf)
                .collect(Collectors.joining(",")));

        List<ReferenceBinding> persistedReferences = references.stream()
                .map(reference -> new ReferenceBinding(reference.pictureId(), reference.role()))
                .toList();
        return new ImageCreationResult(saved.id(), saved.url(), mediaType, PROVIDER_TAG, model,
                references.size(), persistedReferences, Map.copyOf(metadata));
    }

    private static byte[] decodeResult(String base64) {
        String value = base64;
        int comma = value.indexOf(',');
        if (value.startsWith("data:") && comma >= 0) {
            value = value.substring(comma + 1);
        }
        try {
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException failure) {
            throw new BusinessException(ErrorCode.IMAGE_GENERATION_FAILED, "参考生图结果无法解码");
        }
    }

    private static String resolveMediaType(ImageGenerationResult generated, byte[] bytes) {
        Object declared = generated.metadata() == null ? null : generated.metadata().get("mediaType");
        if (declared instanceof String value && value.startsWith("image/")) {
            return value;
        }
        String detected = ReferenceImageNormalizer.detectMediaType(bytes);
        if (detected == null) {
            throw new BusinessException(ErrorCode.IMAGE_FORMAT_INVALID, "参考生图结果格式不受支持");
        }
        return detected;
    }

    private static String metadataValue(ImageGenerationResult generated, String key, String fallback) {
        Object value = generated.metadata() == null ? null : generated.metadata().get(key);
        return value instanceof String text && !text.isBlank() ? text : fallback;
    }

    /** 名称只用于图库展示：去换行并截断，避免 multipart 字段注入。 */
    private static String buildName(String prompt, int referenceCount) {
        String single = prompt.replace("\r", " ").replace("\n", " ").trim();
        if (single.isEmpty()) {
            single = "参考生图";
        }
        if (single.length() > NAME_MAX_LENGTH) {
            single = single.substring(0, NAME_MAX_LENGTH);
        }
        return "参考生图-" + referenceCount + "张-" + single;
    }

    private static String currentConversationId() {
        TurnExecutionContext turn = TurnExecutionContext.get();
        if (turn == null || turn.conversationKey() == null) {
            return null;
        }
        String key = turn.conversationKey();
        int separator = key.lastIndexOf(':');
        if (separator >= 0 && separator + 1 < key.length()) {
            return key.substring(separator + 1);
        }
        return key.isBlank() ? null : key;
    }

    private void indexAfterSave(GalleryPicture picture, byte[] bytes, String mediaType) {
        if (profiles == null) {
            return;
        }
        try {
            profiles.analyzeDirect(picture, bytes, mediaType);
        } catch (RuntimeException failure) {
            log.warn("[ReferenceImage] 图片已保存但画像索引失败 pictureId={}", picture.id(), failure);
        }
    }
}
