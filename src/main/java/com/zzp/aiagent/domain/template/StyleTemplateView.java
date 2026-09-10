package com.zzp.aiagent.domain.template;

import java.time.Instant;
import java.util.UUID;

/**
 * 统一只读模板 VO：系统模板（YAML）与个人模板（ai V4）在这里合流。
 *
 * <p>外部只用 {@link #ref} 引用模板，形如 {@code system:<code>} 或 {@code user:<uuid>}；
 * {@link #code} 与 {@link #id} 只作为前端分组的辅助字段，不作为引用键。
 *
 * <p>{@link #editable} 是权限标记，不是「本人模板」的同义词：系统模板永远
 * {@code editable=false}，个人模板永远 {@code editable=true}。停用模板在
 * 生成引用时不会出现在解析结果里，但会出现在 {@code source=mine} 的列表中，
 * 用户才能重新启用。
 *
 * @param ref                 规范引用 {@code system:<code>} / {@code user:<uuid>}
 * @param name                展示名称
 * @param prompt              正向模板内容
 * @param negativePrompt      负向模板内容；可空
 * @param suggestedDimensions 建议尺寸；可空
 * @param source              来源
 * @param enabled             是否启用；系统模板恒为 true
 * @param editable            是否可编辑；系统模板恒为 false
 * @param category            系统模板分类；个人模板为 null
 * @param scene               系统模板场景；个人模板为 null
 * @param code                系统模板 code；个人模板为 null
 * @param id                  个人模板 UUID；系统模板为 null
 * @param createdAt           创建时间；系统模板为 null
 * @param updatedAt           更新时间；系统模板为 null
 */
public record StyleTemplateView(
        String ref,
        String name,
        String prompt,
        String negativePrompt,
        String suggestedDimensions,
        Source source,
        boolean enabled,
        boolean editable,
        String category,
        String scene,
        String code,
        UUID id,
        Instant createdAt,
        Instant updatedAt
) {

    /** 模板来源。 */
    public enum Source {
        /** 系统内置（YAML 只读）。 */
        SYSTEM,
        /** 用户个人（ai V4，owner-scoped）。 */
        USER
    }

    /** 由系统 YAML 模板构造只读视图。 */
    public static StyleTemplateView fromSystem(StyleTemplate template) {
        if (template == null) {
            return null;
        }
        return new StyleTemplateView(
                StyleTemplateRef.SYSTEM_PREFIX + template.code(),
                template.name(),
                template.prompt(),
                template.negativePrompt(),
                template.suggestedDimensions(),
                Source.SYSTEM,
                true,
                false,
                template.category(),
                template.scene(),
                template.code(),
                null,
                null,
                null);
    }

    /** 由个人模板实体构造视图（含停用项，供 {@code source=mine} 列表展示）。 */
    public static StyleTemplateView fromUser(UserStyleTemplate template) {
        if (template == null) {
            return null;
        }
        return new StyleTemplateView(
                template.ref(),
                template.name(),
                template.prompt(),
                template.negativePrompt(),
                template.suggestedDimensions(),
                Source.USER,
                template.enabled(),
                true,
                null,
                null,
                null,
                template.id(),
                template.createdAt(),
                template.updatedAt());
    }
}
