package com.zzp.aiagent.service.impl;

import com.zzp.aiagent.domain.template.TemplateInputPolicy;
import com.zzp.aiagent.domain.template.UserStyleTemplate;
import com.zzp.aiagent.domain.template.UserStyleTemplateDraft;
import com.zzp.aiagent.domain.template.UserStyleTemplatePatch;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.repository.UserStyleTemplateRepository;
import com.zzp.aiagent.service.UserStyleTemplateService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link UserStyleTemplateService} 默认实现。
 *
 * <p>关键约束与失败语义：
 * <ul>
 *   <li><b>20 个上限</b>：在同一个事务里「先计数再插入」，10 人 Alpha 不为此增加计数表或分布式锁；</li>
 *   <li><b>同名冲突</b>：先按 {@code lower(name)} 预检给稳定错误码，再依赖部分唯一索引兜底并发写，
 *       捕获 {@link DuplicateKeyException} 转成同一个 {@code CONFLICT_ERROR}；</li>
 *   <li><b>不可枚举</b>：更新/删除的目标由 repository 按 {@code owner_user_id + deleted_at IS NULL}
 *       在 SQL 层过滤，未命中一律 {@code RESOURCE_NOT_FOUND}，不区分「他人」与「不存在」；</li>
 *   <li><b>停用不是删除</b>：列表可见、可更新、可删除、可重新启用，但不会出现在生成解析结果里。</li>
 * </ul>
 */
@Service
@Profile("!test")
@Slf4j
public class UserStyleTemplateServiceImpl implements UserStyleTemplateService {

    private final UserStyleTemplateRepository repository;

    public UserStyleTemplateServiceImpl(UserStyleTemplateRepository repository) {
        this.repository = repository;
    }

    @Override
    public List<UserStyleTemplate> listMine(long ownerUserId) {
        requireOwner(ownerUserId);
        return repository.findActiveByOwner(ownerUserId);
    }

    @Override
    @Transactional
    public UserStyleTemplate create(long ownerUserId, UserStyleTemplateDraft draft) {
        requireOwner(ownerUserId);
        if (draft == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "模板内容不能为空");
        }

        String name = TemplateInputPolicy.requireName(draft.name());
        String prompt = TemplateInputPolicy.requirePrompt(draft.prompt());
        String negativePrompt = TemplateInputPolicy.optionalNegativePrompt(draft.negativePrompt());
        String dimensions = TemplateInputPolicy.optionalDimensions(draft.suggestedDimensions());

        long active = repository.countActiveByOwner(ownerUserId);
        if (active >= UserStyleTemplate.MAX_ACTIVE_PER_USER) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "个人风格模板最多 " + UserStyleTemplate.MAX_ACTIVE_PER_USER + " 个");
        }
        rejectDuplicateName(ownerUserId, name, null);

        Instant now = Instant.now();
        UserStyleTemplate created = new UserStyleTemplate(
                UUID.randomUUID(), ownerUserId, name, prompt, negativePrompt, dimensions,
                draft.enabledOrDefault(), now, now, null);
        try {
            UserStyleTemplate stored = repository.insert(created);
            log.info("[UserStyleTemplate] 创建模板 owner={} id={}", ownerUserId, stored.id());
            return stored;
        } catch (DuplicateKeyException conflict) {
            // 预检与插入之间的并发写：由部分唯一索引兜底，对外保持同一个错误码。
            throw duplicateName(name);
        }
    }

    @Override
    @Transactional
    public UserStyleTemplate update(long ownerUserId, UUID id, UserStyleTemplatePatch patch) {
        requireOwner(ownerUserId);
        if (id == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "模板不存在");
        }
        if (patch == null || patch.empty()) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "请求未携带任何需要更新的字段");
        }

        UserStyleTemplate current = repository.findActiveByOwnerAndId(ownerUserId, id)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "模板不存在"));

        // 三态语义：字段缺失或空白=不修改；空串=清空（仅可空字段）；非空=校验后写入。
        // name/prompt 不可清空，因此空白按「不修改」处理，避免前端漏传字段时把内容写坏。
        String name = isBlank(patch.name()) ? current.name() : TemplateInputPolicy.requireName(patch.name());
        String prompt = isBlank(patch.prompt()) ? current.prompt() : TemplateInputPolicy.requirePrompt(patch.prompt());
        String negativePrompt = patch.negativePrompt() == null
                ? current.negativePrompt()
                : TemplateInputPolicy.optionalNegativePrompt(patch.negativePrompt());
        String dimensions = patch.suggestedDimensions() == null
                ? current.suggestedDimensions()
                : TemplateInputPolicy.optionalDimensions(patch.suggestedDimensions());
        boolean enabled = patch.enabled() == null ? current.enabled() : patch.enabled();

        if (!TemplateInputPolicy.nameKey(name).equals(TemplateInputPolicy.nameKey(current.name()))) {
            rejectDuplicateName(ownerUserId, name, id);
        }

        try {
            return repository.update(ownerUserId, id, name, prompt, negativePrompt, dimensions, enabled)
                    .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "模板不存在"));
        } catch (DuplicateKeyException conflict) {
            throw duplicateName(name);
        }
    }

    @Override
    public boolean delete(long ownerUserId, UUID id) {
        requireOwner(ownerUserId);
        if (id == null) {
            return false;
        }
        boolean deleted = repository.softDelete(ownerUserId, id);
        if (deleted) {
            log.info("[UserStyleTemplate] 软删除模板 owner={} id={}", ownerUserId, id);
        }
        return deleted;
    }

    @Override
    public Optional<UserStyleTemplate> findEnabled(long ownerUserId, UUID id) {
        requireOwner(ownerUserId);
        if (id == null) {
            return Optional.empty();
        }
        return repository.findEnabledByOwnerAndId(ownerUserId, id);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 同名（大小写不敏感）预检；{@code selfId} 非空时跳过模板自身。 */
    private void rejectDuplicateName(long ownerUserId, String name, UUID selfId) {
        String nameKey = TemplateInputPolicy.nameKey(name);
        repository.findActiveByOwnerAndNameKey(ownerUserId, nameKey)
                .filter(existing -> selfId == null || !selfId.equals(existing.id()))
                .ifPresent(existing -> {
                    throw duplicateName(name);
                });
    }

    private static BusinessException duplicateName(String name) {
        return new BusinessException(ErrorCode.CONFLICT_ERROR, "已存在同名模板: " + name);
    }

    private static void requireOwner(long ownerUserId) {
        if (ownerUserId <= 0) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "模板所有者非法");
        }
    }
}
