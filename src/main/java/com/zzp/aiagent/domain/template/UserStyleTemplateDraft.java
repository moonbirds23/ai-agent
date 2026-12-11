package com.zzp.aiagent.domain.template;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 创建个人风格模板的请求体（{@code POST /api/v1/ai/style-templates}）。
 *
 * <p>owner 一律来自服务端身份，不接受客户端传入；不存在版本、分享、封面、审核状态字段。
 *
 * @param name                必填，trim 后 1~50 字符
 * @param prompt              必填，trim 后 1~2000 字符
 * @param negativePrompt      可空，trim 后 1~1000 字符
 * @param suggestedDimensions 可空，只允许 {@link TemplateInputPolicy#ALLOWED_DIMENSIONS}
 * @param enabled             可空，默认 {@code true}
 */
@Schema(description = "创建个人风格模板")
public record UserStyleTemplateDraft(
        @Schema(description = "模板名称", example = "我的电影感")
        String name,

        @Schema(description = "正向模板 prompt", example = "电影感光影，细腻层次，浅景深")
        String prompt,

        @Schema(description = "负向 prompt", example = "低清晰度，文字水印")
        String negativePrompt,

        @Schema(description = "建议尺寸", example = "1024x1024")
        String suggestedDimensions,

        @Schema(description = "是否启用，默认 true", example = "true")
        Boolean enabled
) {

    /** 是否启用；未传按启用处理。 */
    public boolean enabledOrDefault() {
        return enabled == null || enabled;
    }
}
