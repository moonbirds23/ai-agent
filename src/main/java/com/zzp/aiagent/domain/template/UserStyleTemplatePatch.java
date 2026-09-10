package com.zzp.aiagent.domain.template;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 更新个人风格模板的请求体（{@code PUT|PATCH /api/v1/ai/style-templates/{id}}）。
 *
 * <p>更新接口同时处理启用/停用，不另建状态接口。字段语义固定为三态，缺省即「不修改」：
 * <ul>
 *   <li>{@code null} / 字段缺失：<b>不修改</b>该字段；</li>
 *   <li>空白字符串：仅对可空字段（{@code negativePrompt}、{@code suggestedDimensions}）表示<b>清空</b>；</li>
 *   <li>非空值：校验后写入。</li>
 * </ul>
 * {@code name} 与 {@code prompt} 不可清空，空白视为「不修改」。
 *
 * @param name                新的模板名称；null 不修改
 * @param prompt              新的正向 prompt；null 不修改
 * @param negativePrompt      新的负向 prompt；null 不修改，空白清空
 * @param suggestedDimensions 新的建议尺寸；null 不修改，空白清空
 * @param enabled             新的启用状态；null 不修改
 */
@Schema(description = "更新个人风格模板（含启用/停用）")
public record UserStyleTemplatePatch(
        @Schema(description = "模板名称；不传不修改")
        String name,

        @Schema(description = "正向模板 prompt；不传不修改")
        String prompt,

        @Schema(description = "负向 prompt；传空串表示清空，不传不修改")
        String negativePrompt,

        @Schema(description = "建议尺寸；传空串表示清空，不传不修改")
        String suggestedDimensions,

        @Schema(description = "启用状态；不传不修改")
        Boolean enabled
) {

    /** 是否携带了任何需要变更的字段。 */
    public boolean empty() {
        return name == null && prompt == null && negativePrompt == null
                && suggestedDimensions == null && enabled == null;
    }
}
