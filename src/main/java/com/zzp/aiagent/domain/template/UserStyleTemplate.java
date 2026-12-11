package com.zzp.aiagent.domain.template;

import java.time.Instant;
import java.util.UUID;

/**
 * 个人风格模板实体，对应 {@code ai.user_style_template}（ai V4）。
 *
 * <p>owner-scoped：所有读写都必须携带 {@code ownerUserId}，服务层不允许先按 id 读取再在内存判断归属，
 * 否则会暴露「他人的 UUID 是否存在」。
 *
 * <p>表内不保存审核状态、版本、封面、分享或市场字段；生成的审核在合并后的最终 prompt 上做。
 *
 * @param id                  服务端生成的主键 UUID，外部引用为 {@code user:<id>}
 * @param ownerUserId         所有者，来源为服务端身份，不接受客户端传入
 * @param name                模板名称，trim 后 1~50 字符，同一用户活动模板内大小写不敏感唯一
 * @param prompt              正向模板内容，trim 后 1~2000 字符
 * @param negativePrompt      可空负向内容，trim 后 1~1000 字符，空白视为 null
 * @param suggestedDimensions 可空建议尺寸，只允许 {@link TemplateInputPolicy#ALLOWED_DIMENSIONS}
 * @param enabled             是否启用；停用模板在读取与生成引用时按不存在处理
 * @param createdAt           创建时间
 * @param updatedAt           最近更新时间
 * @param deletedAt           软删除时间；非空即对用户不可见
 */
public record UserStyleTemplate(
        UUID id,
        long ownerUserId,
        String name,
        String prompt,
        String negativePrompt,
        String suggestedDimensions,
        boolean enabled,
        Instant createdAt,
        Instant updatedAt,
        Instant deletedAt
) {

    /** 外部引用前缀：{@code user:<uuid>}。 */
    public static final String REF_PREFIX = "user:";

    /** 每用户最多活动模板数（邀请制 Alpha 不做计数表或分布式锁，service 在事务内校验）。 */
    public static final int MAX_ACTIVE_PER_USER = 20;

    /** 外部引用值，形如 {@code user:0b0c...}。 */
    public String ref() {
        return REF_PREFIX + id;
    }

    /** 是否对用户可见（未软删）。 */
    public boolean active() {
        return deletedAt == null;
    }
}
