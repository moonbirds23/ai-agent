package com.zzp.aiagent.service;

import com.zzp.aiagent.model.dto.chat.ReferenceBinding;

import java.util.List;
import java.util.Map;

/**
 * 「显式参考图生图」总编排（Stage G4.4），由 feature flag {@code REFERENCE_IMAGE_FEATURE_ENABLED} 控制。
 *
 * <p>与文生图 {@link ImageGenerationService} 分离：本服务只在请求显式携带 1~3 张参考图时使用，
 * 不改变模式判断、不参与工具调用，也不改变文生图链路。
 *
 * <p>固定编排顺序（每一步失败都在调用供应商之前终止，且越权/失效/数量/格式异常绝不发送任何图片）：
 * <ol>
 *   <li>入参校验：{@link ReferenceBinding#validate}（数量、空 ID、重复 ID、role 白名单、ID 集合一致）
 *       与 {@code generationMethod} 白名单；</li>
 *   <li>多图授权终审：对全部参考图调 core {@code batch-authorize(REFERENCE)}，任何一张无权/失效整批失败；</li>
 *   <li>prompt 文本审核：经 core TMS 决策，{@code BLOCK}/{@code REVIEW}/{@code ERROR} 一律拒绝；</li>
 *   <li>参考图字节下载 + 归一化（{@code ReferenceImageNormalizer}）：格式/体积/边长异常在此终止，
 *       不产生额度预占，也不产生供应商调用；</li>
 *   <li>额度预占 + 供应商调用：{@code REFERENCE_TO_IMAGE} 二次预占通过后才调用 TokenHub；</li>
 *   <li>AI 标识 + 幂等保存：结果字节经 core {@code /internal/v1/pictures/generated} 保存，
 *       幂等键复用 turn key，重放不产生第二张业务记录；</li>
 *   <li>返回永久 {@code pictureId} 与来源元数据，历史只引用 pictureId，不落供应商临时 URL/Base64。</li>
 * </ol>
 *
 * <p>供应商返回的临时结果 URL 与参考图 Base64 不进入返回值、metadata 或任何持久化字段。
 */
public interface ImageCreationService {

    /**
     * feature flag 是否开放参考生图。
     *
     * <p>{@code false} 时调用方必须整体跳过参考生图（文生图链路不受影响），
     * 且 {@link #create} 会 fail-closed 返回稳定错误，不会静默降级。
     */
    boolean isReferenceImageEnabled();

    /**
     * 执行一次「有显式参考图的生图」。
     *
     * @param command 编排入参（prompt、尺寸、参考图与绑定、turn/幂等键）
     * @return 持久化 pictureId + 来源元数据
     * @throws com.zzp.aiagent.exception.BusinessException 参数、授权、审核、额度或供应商失败
     */
    ImageCreationResult create(ImageCreationCommand command);

    /**
     * 一次参考生图编排入参。
     *
     * <p>注意这里<b>没有</b>「是否保存到图库」开关：参考生图固定永久保存（T4），
     * 调用方在 HTTP 层已经拒绝显式 {@code saveGeneratedToGallery=false}。
     *
     * @param prompt              生成指令（用户原始意图，非空；模板合并前的原文）
     * @param dimensions          目标尺寸，形如 {@code 1024x1024}；空则取供应商默认
     * @param referencePictureIds 请求声明的参考图 ID（1~3 张）
     * @param referenceBindings   参考图绑定；可为空，空则按契约默认第一张 SUBJECT、其余 STYLE
     * @param generationMethod    生成方式，AUTO/REFERENCE_IMAGE 合法，TEXT_TO_IMAGE 拒绝
     * @param turnId              已受理 turn 的 ID，用于审核 subjectRef 与保存的幂等归属
     * @param idempotencyKey      保存幂等键，复用 turn key
     * @param templateRef         风格模板引用 {@code system:<code>} / {@code user:<uuid>}；
     *                            可空（不使用模板）。解析失败按「没有模板」处理，不报错。
     */
    record ImageCreationCommand(
            String prompt,
            String dimensions,
            List<Long> referencePictureIds,
            List<ReferenceBinding> referenceBindings,
            String generationMethod,
            String turnId,
            String idempotencyKey,
            String templateRef
    ) {
        public ImageCreationCommand {
            referencePictureIds = referencePictureIds == null ? List.of() : List.copyOf(referencePictureIds);
            referenceBindings = referenceBindings == null ? List.of() : List.copyOf(referenceBindings);
        }

        /** 兼容 G4.4 既有签名：等价于不使用风格模板。 */
        public ImageCreationCommand(String prompt, String dimensions, List<Long> referencePictureIds,
                                    List<ReferenceBinding> referenceBindings, String generationMethod,
                                    String turnId, String idempotencyKey) {
            this(prompt, dimensions, referencePictureIds, referenceBindings, generationMethod,
                    turnId, idempotencyKey, null);
        }
    }

    /**
     * 一次参考生图编排结果。
     *
     * @param pictureId     核心图片服务返回的永久图片 ID（历史唯一引用）
     * @param imageUrl      永久图片地址；供应商临时 URL 已被丢弃
     * @param mediaType     {@code image/png} 或 {@code image/jpeg}
     * @param provider      来源供应商标记，用于 AIGC 溯源
     * @param model         来源模型标记
     * @param referenceCount 实际使用的参考图数量
     * @param references    归一化后的参考图绑定（ID + role）
     * @param metadata      平台侧元数据（含 AI 标识与来源）
     */
    record ImageCreationResult(
            Long pictureId,
            String imageUrl,
            String mediaType,
            String provider,
            String model,
            int referenceCount,
            List<ReferenceBinding> references,
            Map<String, Object> metadata
    ) {}
}
