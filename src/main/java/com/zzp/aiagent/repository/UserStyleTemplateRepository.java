package com.zzp.aiagent.repository;

import com.zzp.aiagent.domain.template.UserStyleTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 个人风格模板持久化（{@code ai.user_style_template}）。
 *
 * <p><b>owner 约束是 SQL 级要求，不是调用方约定</b>：所有方法都带 {@code owner_user_id}，
 * 实现必须把 owner 与 {@code deleted_at IS NULL} 写进 WHERE，不允许先按 id 查询再在内存判断归属；
 * 违规实现会让「他人 UUID」与「已删除」产生可区分的响应，从而暴露资源存在性。
 */
public interface UserStyleTemplateRepository {

    /** 本人未删除模板，按最近更新倒序；包含停用项，用户才能在列表里重新启用。 */
    List<UserStyleTemplate> findActiveByOwner(long ownerUserId);

    /** 本人未删除模板（不论启用状态），用于更新与软删除前的存在性判定。 */
    Optional<UserStyleTemplate> findActiveByOwnerAndId(long ownerUserId, UUID id);

    /** 本人生效模板（未删除且启用），用于生成引用解析。 */
    Optional<UserStyleTemplate> findEnabledByOwnerAndId(long ownerUserId, UUID id);

    /** 本人未删除模板中是否已有同名（大小写不敏感）记录。 */
    Optional<UserStyleTemplate> findActiveByOwnerAndNameKey(long ownerUserId, String nameKey);

    /** 本人活动模板数量，用于 20 个上限校验。 */
    long countActiveByOwner(long ownerUserId);

    /** 插入并回读（id 由服务端生成）。 */
    UserStyleTemplate insert(UserStyleTemplate template);

    /** 全量覆盖可变字段并回读；未命中（他人/已删除/不存在）返回空。 */
    Optional<UserStyleTemplate> update(long ownerUserId, UUID id, String name, String prompt,
                                       String negativePrompt, String suggestedDimensions, boolean enabled);

    /** 软删除；未命中（他人/已删除/不存在）返回 false。 */
    boolean softDelete(long ownerUserId, UUID id);
}
