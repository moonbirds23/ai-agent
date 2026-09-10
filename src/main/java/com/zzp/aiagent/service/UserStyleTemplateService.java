package com.zzp.aiagent.service;

import com.zzp.aiagent.domain.template.UserStyleTemplate;
import com.zzp.aiagent.domain.template.UserStyleTemplateDraft;
import com.zzp.aiagent.domain.template.UserStyleTemplatePatch;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 个人风格模板的 owner-scoped CRUD（邀请制 Alpha T3）。
 *
 * <p>所有方法都要求调用方传入已由服务端身份解析出的 {@code ownerUserId}，客户端永远不能指定 owner。
 * 他人的 UUID、已软删除的模板、以及「停用」的模板在读取与生成引用时统一按不存在处理，
 * 响应不得区分「不存在」与「不属于你」，否则可以枚举他人资源。
 *
 * <p>不实现审核状态机：创建/修改只做长度、空白、尺寸枚举与基础危险输入检查；
 * 真正的审核发生在生成时对合并后的最终 prompt 调用 core TMS。
 */
public interface UserStyleTemplateService {

    /** 本人活动模板（含停用），按最近更新倒序。用于 {@code source=mine} 列表。 */
    List<UserStyleTemplate> listMine(long ownerUserId);

    /**
     * 创建本人模板。
     *
     * @throws com.zzp.aiagent.exception.BusinessException 参数非法、超过 20 个上限或同名冲突
     */
    UserStyleTemplate create(long ownerUserId, UserStyleTemplateDraft draft);

    /**
     * 更新本人模板（含启用/停用）。
     *
     * @throws com.zzp.aiagent.exception.BusinessException 目标不存在/不属于本人/已删除、参数非法或同名冲突
     */
    UserStyleTemplate update(long ownerUserId, UUID id, UserStyleTemplatePatch patch);

    /**
     * 软删除本人模板。
     *
     * @return {@code false} 表示目标不存在、不属于本人或已删除（对外一律按不存在处理）
     */
    boolean delete(long ownerUserId, UUID id);

    /** 本人生效模板（未删除且启用）；停用或已删除一律返回空。 */
    Optional<UserStyleTemplate> findEnabled(long ownerUserId, UUID id);
}
