package com.zzp.aiagent.image;

import com.zzp.aiagent.api.tokenhub.TokenHubHyImageProvider;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.service.ReferenceImageProvider;
import com.zzp.aiagent.usage.UsageAction;
import com.zzp.aiagent.usage.UsageLimitException;
import com.zzp.aiagent.usage.UsagePaidProviderAspect;
import com.zzp.aiagent.usage.UsageSecondaryActionService;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <h3>测试目的</h3>
 * 验证 TokenHub 参考生图切点是 REFERENCE_TO_IMAGE 的最后一道进程内关口：被拒时供应商调用绝不发生。
 *
 * <h3>测试分类</h3>
 * 单元测试：直接调用切面方法，二次预占服务为 Mockito 替身。
 */
@DisplayName("TokenHub 参考生图额度关口")
class ReferenceImageUsageGateTest {

    @Test
    @DisplayName("放行时按 REFERENCE_TO_IMAGE 记账并调用供应商")
    void allowedCallIsChargedAsReferenceToImage() throws Throwable {
        UsageSecondaryActionService usage = mock(UsageSecondaryActionService.class);
        // 放行的预占把调用原样透传给供应商。
        doAnswer(invocation -> ((java.util.concurrent.Callable<?>) invocation.getArgument(1)).call())
                .when(usage).execute(any(), any());
        ProceedingJoinPoint call = mock(ProceedingJoinPoint.class);
        when(call.proceed()).thenReturn("generated");

        Object result = new UsagePaidProviderAspect(usage).referenceImage(call);

        assertThat(result).isEqualTo("generated");
        verify(call).proceed();
        ArgumentCaptor<UsageAction> action = ArgumentCaptor.forClass(UsageAction.class);
        verify(usage).execute(action.capture(), any());
        assertThat(action.getValue()).isEqualTo(UsageAction.REFERENCE_TO_IMAGE);
    }

    @Test
    @DisplayName("额度/准入/重放被拒：供应商调用不发生")
    void refusalNeverReachesTheProvider() throws Throwable {
        UsageSecondaryActionService usage = mock(UsageSecondaryActionService.class);
        when(usage.execute(any(), any())).thenThrow(new UsageLimitException(ErrorCode.CONCURRENCY_LIMITED,
                "PROVIDER_CONCURRENCY_LIMITED", true, null, false, "该付费 AI 动作暂未获准"));
        ProceedingJoinPoint call = mock(ProceedingJoinPoint.class);

        assertThatThrownBy(() -> new UsagePaidProviderAspect(usage).referenceImage(call))
                .isInstanceOf(UsageLimitException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                        .isEqualTo(ErrorCode.CONCURRENCY_LIMITED.getCode()));

        verify(call, never()).proceed();
    }

    @Test
    @DisplayName("切点表达式绑定 TokenHubHyImageProvider.generate（类名/方法名拼写错误会让关口静默失效）")
    void pointcutExpressionTargetsTokenHubGenerate() throws Exception {
        var around = UsagePaidProviderAspect.class
                .getMethod("referenceImage", ProceedingJoinPoint.class)
                .getAnnotation(org.aspectj.lang.annotation.Around.class);

        assertThat(around).isNotNull();
        assertThat(around.value()).contains("com.zzp.aiagent.api.tokenhub.TokenHubHyImageProvider.generate");
        assertThat(TokenHubHyImageProvider.class.getMethod("generate",
                ReferenceImageProvider.ReferenceImageRequest.class)).isNotNull();
    }
}
