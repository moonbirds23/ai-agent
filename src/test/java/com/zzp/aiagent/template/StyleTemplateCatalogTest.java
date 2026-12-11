package com.zzp.aiagent.template;

import com.zzp.aiagent.domain.template.StyleTemplate;
import com.zzp.aiagent.domain.template.StyleTemplateProperties;
import com.zzp.aiagent.domain.template.StyleTemplateView;
import com.zzp.aiagent.domain.template.UserStyleTemplate;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.service.StyleTemplateCatalog;
import com.zzp.aiagent.service.UserStyleTemplateService;
import com.zzp.aiagent.service.impl.StyleTemplateServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <h3>测试目的</h3>
 * 验证系统模板与个人模板合并成统一只读 VO 的列表与解析语义。
 *
 * <h3>关键验证点</h3>
 * - source=all|system|mine 的过滤与默认值；
 * - 系统模板可读不可编辑，个人模板可编辑；
 * - 引用统一为 system:&lt;code&gt; / user:&lt;uuid&gt;，旧裸系统 code 兼容读取；
 * - user: 引用只解析本人启用模板，他人/停用/已删除/非法形状一律 empty。
 */
@DisplayName("StyleTemplateCatalog：系统与个人模板统一视图")
@Tag("unit")
class StyleTemplateCatalogTest {

    private static final long ALICE = 7001L;
    private static final long BOB = 7002L;

    private UserStyleTemplateService userTemplates;
    private StyleTemplateCatalog catalog;

    private UserStyleTemplate aliceTemplate;
    private UserStyleTemplate aliceDisabled;
    private UserStyleTemplate bobTemplate;

    @BeforeEach
    void setUp() {
        List<StyleTemplate> system = List.of(
                new StyleTemplate("ppt-business-flat", "PPT 商务扁平插画", "work_study", "ppt",
                        List.of("PPT"), "扁平矢量插画", "避免写实", "16:9"),
                new StyleTemplate("cute-sticker", "社交媒体可爱贴纸风", "creative", "social",
                        List.of("贴纸"), "手绘贴纸", null, "1:1"));
        StyleTemplateProperties properties = new StyleTemplateProperties();
        properties.setStyles(system);

        aliceTemplate = userTemplate(ALICE, "我的电影感", true);
        aliceDisabled = userTemplate(ALICE, "已停用", false);
        bobTemplate = userTemplate(BOB, "Bob 模板", true);

        userTemplates = mock(UserStyleTemplateService.class);
        when(userTemplates.listMine(ALICE)).thenReturn(List.of(aliceTemplate, aliceDisabled));
        when(userTemplates.listMine(BOB)).thenReturn(List.of(bobTemplate));
        when(userTemplates.findEnabled(eq(ALICE), eq(aliceTemplate.id()))).thenReturn(Optional.of(aliceTemplate));
        when(userTemplates.findEnabled(eq(ALICE), eq(aliceDisabled.id()))).thenReturn(Optional.empty());
        when(userTemplates.findEnabled(eq(BOB), any())).thenReturn(Optional.empty());

        catalog = new StyleTemplateCatalog(new StyleTemplateServiceImpl(properties), userTemplates);
    }

    private static UserStyleTemplate userTemplate(long owner, String name, boolean enabled) {
        Instant now = Instant.now();
        return new UserStyleTemplate(UUID.randomUUID(), owner, name, name + " 的 prompt",
                null, "1024x1024", enabled, now, now, null);
    }

    @Nested
    @DisplayName("统一列表")
    class ListView {

        @Test
        @DisplayName("默认 all：系统在前、个人在后，两种来源字段口径不同")
        void listsSystemThenMine() {
            List<StyleTemplateView> views = catalog.list(ALICE, null);

            assertThat(views).hasSize(4);
            StyleTemplateView system = views.getFirst();
            assertThat(system.ref()).isEqualTo("system:ppt-business-flat");
            assertThat(system.source()).isEqualTo(StyleTemplateView.Source.SYSTEM);
            assertThat(system.editable()).isFalse();
            assertThat(system.enabled()).isTrue();
            assertThat(system.code()).isEqualTo("ppt-business-flat");
            assertThat(system.id()).isNull();

            StyleTemplateView mine = views.get(2);
            assertThat(mine.ref()).isEqualTo("user:" + aliceTemplate.id());
            assertThat(mine.source()).isEqualTo(StyleTemplateView.Source.USER);
            assertThat(mine.editable()).isTrue();
            assertThat(mine.code()).isNull();
            assertThat(mine.id()).isEqualTo(aliceTemplate.id());
        }

        @Test
        @DisplayName("mine 包含停用模板，用户才能重新启用")
        void mineIncludesDisabled() {
            List<StyleTemplateView> views = catalog.list(ALICE, "mine");

            assertThat(views).extracting(StyleTemplateView::ref)
                    .containsExactly("user:" + aliceTemplate.id(), "user:" + aliceDisabled.id());
            assertThat(views.get(1).enabled()).isFalse();
        }

        @Test
        @DisplayName("system 只返回系统模板，大小写不敏感")
        void systemOnly() {
            assertThat(catalog.list(ALICE, "system")).extracting(StyleTemplateView::source)
                    .containsOnly(StyleTemplateView.Source.SYSTEM);
            assertThat(catalog.list(ALICE, "  MINE ")).hasSize(2);
        }

        @Test
        @DisplayName("非法 source 报 PARAMS_ERROR")
        void rejectsUnknownSource() {
            assertThatThrownBy(() -> catalog.list(ALICE, "public"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("source");
            assertThat(((BusinessException) org.assertj.core.api.Assertions
                    .catchThrowable(() -> catalog.list(ALICE, "public"))).getCode())
                    .isEqualTo(ErrorCode.PARAMS_ERROR.getCode());
            assertThat(StyleTemplateCatalog.normalizeSource(" ")).isEqualTo(StyleTemplateCatalog.SOURCE_ALL);
        }
    }

    @Nested
    @DisplayName("生成期解析")
    class Resolve {

        @Test
        @DisplayName("带前缀与旧裸系统 code 都能解析")
        void resolvesSystemByPrefixedAndLegacyCode() {
            assertThat(catalog.resolve(ALICE, "system:ppt-business-flat")).isPresent();
            assertThat(catalog.resolve(ALICE, "ppt-business-flat")).isPresent();
            assertThat(catalog.resolve(ALICE, "PPT-Business-Flat")).isPresent();
            assertThat(catalog.resolve(ALICE, "system:not-exist")).isEmpty();
        }

        @Test
        @DisplayName("本人启用模板可解析；他人/停用解析为空")
        void resolvesOwnerScopedUserTemplate() {
            assertThat(catalog.resolve(ALICE, aliceTemplate.ref())).isPresent();
            assertThat(catalog.resolve(ALICE, aliceDisabled.ref())).isEmpty();
            assertThat(catalog.resolve(BOB, aliceTemplate.ref())).isEmpty();
            assertThat(catalog.resolve(ALICE, bobTemplate.ref())).isEmpty();
        }

        @Test
        @DisplayName("非法引用与空引用返回空，不抛异常、不区分失败原因")
        void resolvesMalformedRefToEmpty() {
            assertThat(catalog.resolve(ALICE, (String) null)).isEmpty();
            assertThat(catalog.resolve(ALICE, "   ")).isEmpty();
            assertThat(catalog.resolve(ALICE, "user:not-a-uuid")).isEmpty();
            assertThat(catalog.resolve(ALICE, "other:ppt-business-flat")).isEmpty();
        }
    }
}
