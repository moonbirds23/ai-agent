package com.zzp.aiagent.template;

import com.zzp.aiagent.domain.template.TemplateInputPolicy;
import com.zzp.aiagent.domain.template.UserStyleTemplate;
import com.zzp.aiagent.domain.template.UserStyleTemplateDraft;
import com.zzp.aiagent.domain.template.UserStyleTemplatePatch;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.repository.UserStyleTemplateRepository;
import com.zzp.aiagent.service.UserStyleTemplateService;
import com.zzp.aiagent.service.impl.UserStyleTemplateServiceImpl;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * <h3>测试目的</h3>
 * 验证 owner-scoped 个人模板服务的 CRUD 语义：创建、更新（含启用/停用）、软删除、
 * 20 个上限、名称冲突与跨用户不可见。
 *
 * <h3>测试分类</h3>
 * 纯单元测试。用内存假仓储替代 PostgreSQL，但 owner + deleted_at 过滤、大小写不敏感
 * 唯一性等口径与真实 SQL 保持一致，否则测试无法暴露越权与重名问题。
 *
 * <h3>关键验证点</h3>
 * - 他人的 UUID 一律按不存在处理（RESOURCE_NOT_FOUND），不区分「不存在」与「不是你的」；
 * - 软删除后不可见、不可更新，且名称可以复用；
 * - 停用不是删除：列表可见、可更新、可重新启用，但生成解析拿不到；
 * - 第 21 个模板被拒绝；同名（大小写不敏感）被拒绝；
 * - 并发写导致的部分唯一索引冲突被映射成同一个 CONFLICT_ERROR。
 */
@DisplayName("UserStyleTemplateService：个人模板 CRUD")
@Tag("unit")
class UserStyleTemplateServiceImplTest {

    private static final long ALICE = 7001L;
    private static final long BOB = 7002L;

    private InMemoryUserStyleTemplateRepository repository;
    private UserStyleTemplateService service;

    @BeforeEach
    void setUp() {
        repository = new InMemoryUserStyleTemplateRepository();
        service = new UserStyleTemplateServiceImpl(repository);
    }

    private static UserStyleTemplateDraft draft(String name, String prompt) {
        return new UserStyleTemplateDraft(name, prompt, null, null, null);
    }

    /** 断言调用抛出 BusinessException 且错误码符合预期。 */
    private static void assertCode(ThrowingCallable callable, ErrorCode expected) {
        Throwable thrown = catchThrowable(callable);
        assertThat(thrown).as("应当抛出业务异常").isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getCode()).isEqualTo(expected.getCode());
    }

    @Nested
    @DisplayName("创建")
    class Create {

        @Test
        @DisplayName("创建后可以在本人列表看到，字段被归一化")
        void createsAndLists() {
            UserStyleTemplate created = service.create(ALICE, new UserStyleTemplateDraft(
                    "  我的电影感  ", "  电影感光影  ", "  低清晰度  ", "1024X1024", null));

            assertThat(created.id()).isNotNull();
            assertThat(created.ownerUserId()).isEqualTo(ALICE);
            assertThat(created.name()).isEqualTo("我的电影感");
            assertThat(created.prompt()).isEqualTo("电影感光影");
            assertThat(created.negativePrompt()).isEqualTo("低清晰度");
            assertThat(created.suggestedDimensions()).isEqualTo("1024x1024");
            assertThat(created.enabled()).isTrue();
            assertThat(created.deletedAt()).isNull();

            assertThat(service.listMine(ALICE)).extracting(UserStyleTemplate::id)
                    .containsExactly(created.id());
            assertThat(service.listMine(BOB)).isEmpty();
        }

        @Test
        @DisplayName("enabled=false 时创建即停用")
        void createsDisabled() {
            UserStyleTemplate created = service.create(ALICE,
                    new UserStyleTemplateDraft("停用模板", "内容", null, null, false));

            assertThat(created.enabled()).isFalse();
            assertThat(service.listMine(ALICE)).hasSize(1);
            assertThat(service.findEnabled(ALICE, created.id())).isEmpty();
        }

        @Test
        @DisplayName("空白名称 / 空白 prompt / 非法尺寸都拒绝，且不落库")
        void rejectsInvalidInput() {
            assertCode(() -> service.create(ALICE, draft("  ", "内容")), ErrorCode.PARAMS_ERROR);
            assertCode(() -> service.create(ALICE, draft("名称", "  ")), ErrorCode.PARAMS_ERROR);
            assertCode(() -> service.create(ALICE,
                    new UserStyleTemplateDraft("名称", "内容", null, "16:9", null)), ErrorCode.PARAMS_ERROR);
            assertThat(repository.rows).isEmpty();
        }

        @Test
        @DisplayName("同名冲突大小写不敏感，不同用户互不影响")
        void rejectsDuplicateNamePerOwner() {
            service.create(ALICE, draft("My Style", "内容"));

            assertCode(() -> service.create(ALICE, draft("my style", "内容")), ErrorCode.CONFLICT_ERROR);
            assertCode(() -> service.create(ALICE, draft("  My Style  ", "内容")), ErrorCode.CONFLICT_ERROR);

            assertThat(service.create(BOB, draft("My Style", "内容"))).isNotNull();
        }

        @Test
        @DisplayName("第 21 个活动模板被拒绝")
        void enforcesTwentyLimit() {
            for (int index = 0; index < UserStyleTemplate.MAX_ACTIVE_PER_USER; index++) {
                service.create(ALICE, draft("模板-" + index, "内容-" + index));
            }

            assertCode(() -> service.create(ALICE, draft("模板-20", "内容")), ErrorCode.PARAMS_ERROR);
            assertThatThrownBy(() -> service.create(ALICE, draft("模板-20", "内容")))
                    .hasMessageContaining(String.valueOf(UserStyleTemplate.MAX_ACTIVE_PER_USER));
            assertThat(service.listMine(BOB)).isEmpty();
            assertThat(service.create(BOB, draft("模板-20", "内容"))).isNotNull();
        }

        @Test
        @DisplayName("数据库唯一索引兜底：插入时冲突映射为 CONFLICT_ERROR")
        void mapsIndexConflictToBusinessError() {
            repository.failNextInsertWithDuplicateKey = true;

            assertCode(() -> service.create(ALICE, draft("并发模板", "内容")), ErrorCode.CONFLICT_ERROR);
        }
    }

    @Nested
    @DisplayName("更新（含启用/停用）")
    class Update {

        @Test
        @DisplayName("只更新传入的字段")
        void updatesOnlyProvidedFields() {
            UserStyleTemplate created = service.create(ALICE, new UserStyleTemplateDraft(
                    "旧名称", "旧内容", "旧负向", "1024x1024", null));

            UserStyleTemplate updated = service.update(ALICE, created.id(),
                    new UserStyleTemplatePatch("新名称", null, null, null, null));

            assertThat(updated.name()).isEqualTo("新名称");
            assertThat(updated.prompt()).isEqualTo("旧内容");
            assertThat(updated.negativePrompt()).isEqualTo("旧负向");
            assertThat(updated.suggestedDimensions()).isEqualTo("1024x1024");
        }

        @Test
        @DisplayName("空串清空可空字段，空白名称视为不修改")
        void blankClearsOptionalFields() {
            UserStyleTemplate created = service.create(ALICE, new UserStyleTemplateDraft(
                    "名称", "内容", "负向", "1024x1024", null));

            UserStyleTemplate updated = service.update(ALICE, created.id(),
                    new UserStyleTemplatePatch("   ", null, "", "", null));

            assertThat(updated.name()).isEqualTo("名称");
            assertThat(updated.negativePrompt()).isNull();
            assertThat(updated.suggestedDimensions()).isNull();
        }

        @Test
        @DisplayName("停用后可重新启用，且停用期间列表仍可见")
        void togglesEnabled() {
            UserStyleTemplate created = service.create(ALICE, draft("可切换", "内容"));

            UserStyleTemplate disabled = service.update(ALICE, created.id(),
                    new UserStyleTemplatePatch(null, null, null, null, false));
            assertThat(disabled.enabled()).isFalse();
            assertThat(service.findEnabled(ALICE, created.id())).isEmpty();
            assertThat(service.listMine(ALICE)).hasSize(1);

            UserStyleTemplate enabled = service.update(ALICE, created.id(),
                    new UserStyleTemplatePatch(null, null, null, null, true));
            assertThat(enabled.enabled()).isTrue();
            assertThat(service.findEnabled(ALICE, created.id())).isPresent();
        }

        @Test
        @DisplayName("改成自己当前名称（仅大小写变化）不算冲突")
        void renamingToOwnNameIsAllowed() {
            UserStyleTemplate created = service.create(ALICE, draft("My Style", "内容"));

            UserStyleTemplate updated = service.update(ALICE, created.id(),
                    new UserStyleTemplatePatch("my style", null, null, null, null));

            assertThat(updated.name()).isEqualTo("my style");
        }

        @Test
        @DisplayName("改成他人已用的名称冲突")
        void rejectsConflictingRename() {
            service.create(ALICE, draft("已被占用", "内容"));
            UserStyleTemplate second = service.create(ALICE, draft("我的模板", "内容"));

            assertCode(() -> service.update(ALICE, second.id(),
                    new UserStyleTemplatePatch("已被占用", null, null, null, null)),
                    ErrorCode.CONFLICT_ERROR);
        }

        @Test
        @DisplayName("空 patch 拒绝，避免无意义的写放大")
        void rejectsEmptyPatch() {
            UserStyleTemplate created = service.create(ALICE, draft("名称", "内容"));

            assertCode(() -> service.update(ALICE, created.id(),
                    new UserStyleTemplatePatch(null, null, null, null, null)), ErrorCode.PARAMS_ERROR);
        }

        @Test
        @DisplayName("跨用户更新按不存在处理")
        void crossUserUpdateIsNotFound() {
            UserStyleTemplate created = service.create(ALICE, draft("Alice 模板", "内容"));

            assertCode(() -> service.update(BOB, created.id(),
                    new UserStyleTemplatePatch("Bob 改名", null, null, null, null)),
                    ErrorCode.RESOURCE_NOT_FOUND);
            assertThat(service.listMine(ALICE)).extracting(UserStyleTemplate::name)
                    .containsExactly("Alice 模板");
        }
    }

    @Nested
    @DisplayName("软删除")
    class Delete {

        @Test
        @DisplayName("软删除后不可见、不可更新、不可解析，但名称可以复用")
        void softDeleteHidesAndFreesName() {
            UserStyleTemplate created = service.create(ALICE, draft("可删除", "内容"));

            assertThat(service.delete(ALICE, created.id())).isTrue();
            assertThat(service.delete(ALICE, created.id())).isFalse();
            assertThat(service.listMine(ALICE)).isEmpty();
            assertThat(service.findEnabled(ALICE, created.id())).isEmpty();
            assertCode(() -> service.update(ALICE, created.id(),
                    new UserStyleTemplatePatch("再改", null, null, null, null)),
                    ErrorCode.RESOURCE_NOT_FOUND);

            assertThat(service.create(ALICE, draft("可删除", "内容"))).isNotNull();
            assertThat(service.listMine(ALICE)).hasSize(1);
        }

        @Test
        @DisplayName("跨用户删除不生效，也不暴露存在性")
        void crossUserDeleteIsNoop() {
            UserStyleTemplate created = service.create(ALICE, draft("Alice 模板", "内容"));

            assertThat(service.delete(BOB, created.id())).isFalse();
            assertThat(service.listMine(ALICE)).hasSize(1);
        }

        @Test
        @DisplayName("20 个上限只统计活动模板，删除后可再创建")
        void deletedTemplatesDoNotCountTowardsLimit() {
            List<UUID> ids = new ArrayList<>();
            for (int index = 0; index < UserStyleTemplate.MAX_ACTIVE_PER_USER; index++) {
                ids.add(service.create(ALICE, draft("模板-" + index, "内容")).id());
            }
            assertThat(service.delete(ALICE, ids.getFirst())).isTrue();

            assertThat(service.create(ALICE, draft("新模板", "内容"))).isNotNull();
        }
    }

    /**
     * 内存假仓储：owner + deleted_at 过滤、大小写不敏感唯一性口径与真实 SQL 对齐。
     */
    private static final class InMemoryUserStyleTemplateRepository implements UserStyleTemplateRepository {

        private final List<UserStyleTemplate> rows = new ArrayList<>();
        private boolean failNextInsertWithDuplicateKey;

        @Override
        public List<UserStyleTemplate> findActiveByOwner(long ownerUserId) {
            return rows.stream()
                    .filter(row -> row.ownerUserId() == ownerUserId && row.active())
                    .sorted(Comparator.comparing(UserStyleTemplate::updatedAt).reversed())
                    .toList();
        }

        @Override
        public Optional<UserStyleTemplate> findActiveByOwnerAndId(long ownerUserId, UUID id) {
            return rows.stream()
                    .filter(row -> row.ownerUserId() == ownerUserId && row.active() && row.id().equals(id))
                    .findFirst();
        }

        @Override
        public Optional<UserStyleTemplate> findEnabledByOwnerAndId(long ownerUserId, UUID id) {
            return findActiveByOwnerAndId(ownerUserId, id).filter(UserStyleTemplate::enabled);
        }

        @Override
        public Optional<UserStyleTemplate> findActiveByOwnerAndNameKey(long ownerUserId, String nameKey) {
            return rows.stream()
                    .filter(row -> row.ownerUserId() == ownerUserId && row.active()
                            && TemplateInputPolicy.nameKey(row.name()).equals(nameKey))
                    .findFirst();
        }

        @Override
        public long countActiveByOwner(long ownerUserId) {
            return rows.stream().filter(row -> row.ownerUserId() == ownerUserId && row.active()).count();
        }

        @Override
        public UserStyleTemplate insert(UserStyleTemplate template) {
            if (failNextInsertWithDuplicateKey) {
                failNextInsertWithDuplicateKey = false;
                throw new DuplicateKeyException("duplicate key value violates unique constraint");
            }
            Instant now = Instant.now();
            UserStyleTemplate stored = new UserStyleTemplate(
                    template.id() == null ? UUID.randomUUID() : template.id(),
                    template.ownerUserId(), template.name(), template.prompt(),
                    template.negativePrompt(), template.suggestedDimensions(), template.enabled(),
                    template.createdAt() == null ? now : template.createdAt(),
                    template.updatedAt() == null ? now : template.updatedAt(),
                    null);
            rows.add(stored);
            return stored;
        }

        @Override
        public Optional<UserStyleTemplate> update(long ownerUserId, UUID id, String name, String prompt,
                                                  String negativePrompt, String suggestedDimensions,
                                                  boolean enabled) {
            Optional<UserStyleTemplate> current = findActiveByOwnerAndId(ownerUserId, id);
            if (current.isEmpty()) {
                return Optional.empty();
            }
            UserStyleTemplate existing = current.get();
            UserStyleTemplate updated = new UserStyleTemplate(existing.id(), existing.ownerUserId(),
                    name, prompt, negativePrompt, suggestedDimensions, enabled,
                    existing.createdAt(), Instant.now(), existing.deletedAt());
            rows.replaceAll(row -> row.id().equals(id) ? updated : row);
            return Optional.of(updated);
        }

        @Override
        public boolean softDelete(long ownerUserId, UUID id) {
            Optional<UserStyleTemplate> current = findActiveByOwnerAndId(ownerUserId, id);
            if (current.isEmpty()) {
                return false;
            }
            UserStyleTemplate existing = current.get();
            UserStyleTemplate deleted = new UserStyleTemplate(existing.id(), existing.ownerUserId(),
                    existing.name(), existing.prompt(), existing.negativePrompt(),
                    existing.suggestedDimensions(), existing.enabled(),
                    existing.createdAt(), Instant.now(), Instant.now());
            rows.replaceAll(row -> row.id().equals(id) ? deleted : row);
            return true;
        }
    }
}
