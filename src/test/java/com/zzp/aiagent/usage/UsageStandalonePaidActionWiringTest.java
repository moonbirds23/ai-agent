package com.zzp.aiagent.usage;

import com.zzp.aiagent.domain.rag.RagSearchCriteria;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.service.impl.HybridGalleryRetrieverImpl;
import com.zzp.aiagent.service.impl.PictureAiProfileServiceImpl;
import org.junit.jupiter.api.*;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Proves the standalone pointcuts really match the paid flow entry points (a wrong pattern would
 * silently leave those flows unbilled) and that the caller supplied idempotency key survives into
 * the reservation request key.
 */
class UsageStandalonePaidActionWiringTest {
    private UsageStandaloneActionService standalone;
    private PictureAiProfileServiceImpl profiles;
    private HybridGalleryRetrieverImpl retriever;

    @BeforeEach void setup() {
        standalone = mock(UsageStandaloneActionService.class);
        var aspect = new UsageStandalonePaidActionAspect(standalone);
        profiles = proxy(new PictureAiProfileServiceImpl(null, null, null, null, null, null, null, null), aspect);
        retriever = proxy(new HybridGalleryRetrieverImpl(null, null, null, null), aspect);
    }

    @AfterEach void cleanup() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test void everyPictureProfilePaidEntryPointOpensAnImageAnalysisReservation() {
        GalleryPicture picture = new GalleryPicture(42L, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);

        profiles.analyze(42L);
        profiles.index(42L);
        profiles.analyzeDirect(picture, new byte[]{1, 2, 3}, "image/png");
        profiles.analyzeDirectWithBase64(picture, "data:image/png;base64,AAAA", "image/png");

        verify(standalone, times(4)).execute(eq(UsageAction.IMAGE_ANALYSIS),
                startsWith(UsageStandaloneTurnStore.REQUEST_KEY_PREFIX), anyString(), any());
    }

    @Test void semanticSearchEntryPointOpensAGallerySearchReservation() {
        RagSearchCriteria criteria = new RagSearchCriteria("晚霞", null, List.of(), List.of(), List.of(), List.of(),
                false, "overall", 48, 24, 0.25);

        retriever.retrieve(criteria);

        verify(standalone).execute(eq(UsageAction.GALLERY_SEMANTIC_SEARCH),
                startsWith(UsageStandaloneTurnStore.REQUEST_KEY_PREFIX), anyString(), any());
    }

    @Test void callerSuppliedIdempotencyKeyBecomesTheReservationRequestKey() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(UsageStandalonePaidActionAspect.IDEMPOTENCY_HEADER, "client-key-1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        profiles.index(42L);

        verify(standalone).execute(eq(UsageAction.IMAGE_ANALYSIS),
                eq(UsageStandaloneTurnStore.REQUEST_KEY_PREFIX + "IMAGE_ANALYSIS:client-key-1"), anyString(), any());
    }

    @Test void sameFlowWithoutAHeaderGetsAFreshKeyPerInvocation() {
        profiles.index(42L);
        profiles.index(42L);

        verify(standalone, times(2)).execute(eq(UsageAction.IMAGE_ANALYSIS),
                argThat(key -> key.startsWith(UsageStandaloneTurnStore.REQUEST_KEY_PREFIX + "IMAGE_ANALYSIS:auto:")), anyString(), any());
    }

    /** Spring Boot proxies classes (CGLIB), which is what the impl-class pointcuts rely on. */
    private static <T> T proxy(T target, Object aspect) {
        var factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(aspect);
        return factory.getProxy();
    }
}
