package com.zzp.aiagent.template;

import com.zzp.aiagent.common.BaseResponse;
import com.zzp.aiagent.controller.StyleTemplateController;
import com.zzp.aiagent.domain.template.StyleTemplateView;
import com.zzp.aiagent.domain.template.UserStyleTemplate;
import com.zzp.aiagent.domain.template.UserStyleTemplateDraft;
import com.zzp.aiagent.domain.template.UserStyleTemplatePatch;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.security.VerifiedIdentity;
import com.zzp.aiagent.service.StyleTemplateCatalog;
import com.zzp.aiagent.service.UserStyleTemplateService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * <h3>测试目的</h3>
 * 验证四个接口的接线：source 过滤、创建、更新（含启用/停用）、软删除，以及
 * owner 只来自服务端身份、路径 ID 解析失败时按不存在处理。
 *
 * <h3>测试分类</h3>
 * 纯单元测试，直接调用 controller 方法，不启动 Spring 上下文。
 */
@DisplayName("StyleTemplateController：/api/v1/ai/style-templates")
@Tag("unit")
class StyleTemplateControllerTest {

    private static final long ALICE = 7001L;

    private StyleTemplateCatalog catalog;
    private UserStyleTemplateService userTemplates;
    private StyleTemplateController controller;

    @BeforeEach
    void setUp() {
        catalog = mock(StyleTemplateCatalog.class);
        userTemplates = mock(UserStyleTemplateService.class);
        controller = new StyleTemplateController(catalog, userTemplates);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(VerifiedIdentity.ATTRIBUTE, new VerifiedIdentity(ALICE, "test-token", () -> {}));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static UserStyleTemplate template(long owner, String name) {
        Instant now = Instant.now();
        return new UserStyleTemplate(UUID.randomUUID(), owner, name, "prompt", null, null, true, now, now, null);
    }

    @Test
    @DisplayName("GET：source 透传，owner 取自登录身份")
    void listUsesIdentityAndSource() {
        when(catalog.list(ALICE, "mine")).thenReturn(List.of(
                StyleTemplateView.fromUser(template(ALICE, "我的电影感"))));

        BaseResponse<List<StyleTemplateView>> response = controller.list("mine");

        assertThat(response.getData()).hasSize(1);
        assertThat(response.getData().getFirst().ref()).startsWith("user:");
        assertThat(response.getData().getFirst().editable()).isTrue();
        verify(catalog).list(ALICE, "mine");
    }

    @Test
    @DisplayName("POST：创建后返回统一 VO，owner 只能来自身份")
    void createReturnsUnifiedView() {
        when(userTemplates.create(eq(ALICE), any())).thenReturn(template(ALICE, "我的电影感"));

        BaseResponse<StyleTemplateView> response = controller.create(
                new UserStyleTemplateDraft("我的电影感", "prompt", null, null, null));

        assertThat(response.getData().source()).isEqualTo(StyleTemplateView.Source.USER);
        assertThat(response.getData().editable()).isTrue();
        assertThat(response.getData().enabled()).isTrue();
        verify(userTemplates).create(eq(ALICE), any(UserStyleTemplateDraft.class));
    }

    @Test
    @DisplayName("PUT/PATCH：裸 UUID 与 user:<uuid> 都能解析，含启用/停用")
    void updateAcceptsBothIdForms() {
        UserStyleTemplate stored = template(ALICE, "我的电影感");
        when(userTemplates.update(eq(ALICE), eq(stored.id()), any())).thenReturn(stored);

        UserStyleTemplatePatch patch = new UserStyleTemplatePatch(null, null, null, null, false);
        assertThat(controller.update(stored.id().toString(), patch).getData().ref())
                .isEqualTo("user:" + stored.id());
        assertThat(controller.update("user:" + stored.id(), patch).getData().ref())
                .isEqualTo("user:" + stored.id());

        verify(userTemplates, org.mockito.Mockito.times(2)).update(eq(ALICE), eq(stored.id()), any());
    }

    @Test
    @DisplayName("路径 ID 非法时按不存在处理，且不触碰服务层")
    void malformedIdIsNotFound() {
        assertCode(() -> controller.update("not-a-uuid",
                new UserStyleTemplatePatch("新名称", null, null, null, null)),
                ErrorCode.RESOURCE_NOT_FOUND);

        verifyNoInteractions(userTemplates);
    }

    @Test
    @DisplayName("DELETE：软删除成功返回 true，未命中返回 RESOURCE_NOT_FOUND")
    void deleteMapsMissToNotFound() {
        UUID id = UUID.randomUUID();
        when(userTemplates.delete(ALICE, id)).thenReturn(true);
        assertThat(controller.delete(id.toString()).getData()).isTrue();

        UUID foreign = UUID.randomUUID();
        when(userTemplates.delete(ALICE, foreign)).thenReturn(false);
        assertCode(() -> controller.delete(foreign.toString()), ErrorCode.RESOURCE_NOT_FOUND);
    }

    @Test
    @DisplayName("未登录时拒绝，不产生任何服务层调用")
    void requiresIdentity() {
        RequestContextHolder.resetRequestAttributes();

        assertThatThrownBy(() -> controller.list(null))
                .isInstanceOf(com.zzp.aiagent.security.LoginFailure.class);
        verifyNoInteractions(catalog, userTemplates);
    }

    @Test
    @DisplayName("user: 前缀大小写不敏感")
    void idPrefixIsCaseInsensitive() {
        UserStyleTemplate stored = template(ALICE, "我的电影感");
        when(userTemplates.update(eq(ALICE), eq(stored.id()), any())).thenReturn(stored);

        assertThat(controller.update("USER:" + stored.id(),
                new UserStyleTemplatePatch(null, null, null, null, true)).getData().enabled()).isTrue();

        verify(userTemplates).update(eq(ALICE), eq(stored.id()), any());
    }

    /** 断言调用抛出 BusinessException 且错误码符合预期。 */
    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable,
                                   ErrorCode expected) {
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(callable);
        assertThat(thrown).as("应当抛出业务异常").isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getCode()).isEqualTo(expected.getCode());
    }
}
