package com.zzp.aiagent.service;

import com.zzp.aiagent.model.dto.image.ImageGenerationResult;

import java.util.List;

/**
 * 参考生图 provider 能力接口（Stage G4.2），provider-agnostic。
 *
 * <p>与文生图 {@link ImageGenerationService} 明确分离：参考生图入参包含 1~3 张参考图字节，
 * 不把多参考图参数硬塞进文生图接口。
 *
 * <p>实现约定：
 * <ul>
 *   <li>参考图必须已经过归一化（见 {@code ReferenceImageNormalizer}），实现不再重复做体积/尺寸校验；</li>
 *   <li>供应商返回的临时结果 URL 只用于后端即时下载，<b>不得</b>进入 {@link ImageGenerationResult}
 *       的 {@code imageUrl}、metadata 或任何 API/数据库字段；</li>
 *   <li>调用语义为同步、不自动重发：结果不确定时抛稳定业务码让上层决定。</li>
 * </ul>
 */
public interface ReferenceImageProvider {

    /**
     * 执行一次参考生图调用，返回已下载到内存的图片。
     *
     * @param request 参考生图请求（prompt + dimensions + 1~3 张归一化参考图）
     * @return 图片结果；{@code imageUrl} 恒为 {@code null}，字节以 Base64 放在 {@code imageBase64}
     */
    ImageGenerationResult generate(ReferenceImageRequest request);

    /** 稳定的 provider 名称，用于日志与元数据。 */
    String getProviderName();

    /**
     * 单张归一化后的参考图。
     *
     * @param pictureId 参考图 ID
     * @param role      SUBJECT/STYLE/COLOR/COMPOSITION
     * @param mediaType image/png 或 image/jpeg
     * @param bytes     原始图片字节
     * @param width     像素宽
     * @param height    像素高
     */
    record ReferenceImageInput(
            Long pictureId,
            String role,
            String mediaType,
            byte[] bytes,
            int width,
            int height
    ) {}

    /**
     * 一次参考生图调用。
     *
     * @param prompt     生成指令
     * @param dimensions 目标尺寸，形如 {@code 1024x1024}
     * @param references 1~3 张参考图
     * @param footnote   供应商侧短标记（可空）
     */
    record ReferenceImageRequest(
            String prompt,
            String dimensions,
            List<ReferenceImageInput> references,
            String footnote
    ) {
        public ReferenceImageRequest {
            references = references == null ? List.of() : List.copyOf(references);
        }

        /** 参考图数量，供应商参数据此构造。 */
        public int referenceCount() {
            return references.size();
        }
    }
}
