package com.zzp.aiagent.usage;

import com.zzp.aiagent.conversation.TurnExecutionContext;
import com.zzp.aiagent.domain.rag.RagSearchCriteria;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.security.UserExecutionContext;
import com.zzp.aiagent.security.VerifiedIdentity;
import com.zzp.aiagent.usage.admission.*;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.*;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Every paid provider/embedding call site releases its reservation exactly once, the picture-vector
 * embedding belongs to IMAGE_ANALYSIS (never to the query action), and a call that was never
 * reserved fails closed before reaching the provider.
 */
class UsagePaidProviderAspectTest {
    private static final long USER_ID = 7L;

    private UsageReservationService reservations;
    private UsageAdmissionService admission;
    private UsageProperties properties;
    private UsageSecondaryActionService secondary;
    private UsagePaidProviderAspect providerAspect;
    private UsageStandaloneActionService standalone;
    private UsageStandaloneTurnStore turns;
    private UsageStandaloneTurnStore.TurnRef turn;
    private UsageReservation reservation;
    private UUID turnId;

    @BeforeEach void setup() {
        reservations = mock(UsageReservationService.class);
        admission = mock(UsageAdmissionService.class);
        turns = mock(UsageStandaloneTurnStore.class);
        properties = new UsageProperties();
        properties.setAllowlistOnly(false);
        properties.setDailyPlatformBudgetMicros(1_000_000);
        for (var action : List.of(UsageAction.IMAGE_ANALYSIS, UsageAction.GALLERY_SEMANTIC_SEARCH,
                UsageAction.TEXT_TO_IMAGE)) {
            var policy = new UsageProperties.Policy();
            policy.setDailyQuota(10);
            policy.setProvider("zhipu");
            policy.setModel("glm-4.5v");
            properties.getActions().put(action, policy);
        }
        secondary = new UsageSecondaryActionService(reservations, admission, properties);
        providerAspect = new UsagePaidProviderAspect(secondary);
        standalone = new UsageStandaloneActionService(reservations, admission, properties, turns);

        UserExecutionContext.set(new VerifiedIdentity(USER_ID, "token", () -> {}));
        turnId = UUID.randomUUID();
        turn = new UsageStandaloneTurnStore.TurnRef(UUID.randomUUID(), UUID.randomUUID());
        reservation = new UsageReservation(11, USER_ID, turn.conversationId(), turn.turnId(),
                "standalone-key", UsageAction.IMAGE_ANALYSIS, 1, 10, "zhipu", "glm-4.5v", "NOT_SENT", "RESERVED", true);
        when(turns.find(eq(USER_ID), anyString())).thenReturn(Optional.empty());
        when(turns.begin(eq(USER_ID), anyString(), anyString())).thenReturn(turn);
        when(admission.acquire(any())).thenReturn(new AdmissionLease(AdmissionDecision.ALLOWED, "lease",
                System.currentTimeMillis() + 1_000, 0, "u", "p", "m"));
        when(admission.acquireNested(any())).thenReturn(new AdmissionLease(AdmissionDecision.ALLOWED, "nested-lease",
                System.currentTimeMillis() + 1_000, 0, null, "p", "nested-m"));
        when(reservations.reserve(any(), any(), any(), any())).thenReturn(reservation);
    }

    @AfterEach void cleanup() {
        for (UsageStandaloneScope scope = UsageStandaloneScope.current(); scope != null; scope = UsageStandaloneScope.current()) {
            scope.close();
        }
        UserExecutionContext.clear();
        TurnExecutionContext.clear();
    }

    @Test void standaloneSemanticSearchReservesThenRunsTheQueryEmbeddingExactlyOnce() throws Throwable {
        RagSearchCriteria criteria = new RagSearchCriteria("晚霞", null, List.of(), List.of(), List.of(), List.of(),
                false, "overall", 48, 24, 0.25);
        ProceedingJoinPoint search = joinPoint("hits", criteria);

        Object result = standalone.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, "standalone-key", "hash",
                () -> providerAspect.semanticSearch(search));

        assertThat(result).isEqualTo("hits");
        verify(search).proceed();
        verify(reservations, times(1)).reserve(any(), any(), any(), eq(UsageAction.GALLERY_SEMANTIC_SEARCH));
        verify(reservations, times(1)).settle(reservation, null, null, null, true);
        verify(reservations, never()).release(any(), anyString());
        assertThat(criteria.query()).isEqualTo("晚霞");
    }

    @Test void standaloneAnalyzeReservesOnceForVisionAndItsIndexEmbedding() throws Throwable {
        ProceedingJoinPoint vision = joinPoint("analysis");
        ProceedingJoinPoint embedding = joinPoint("vector");

        standalone.execute(UsageAction.IMAGE_ANALYSIS, "standalone-key", "hash", () -> {
            providerAspect.vision(vision);
            return providerAspect.pictureIndexEmbedding(embedding);
        });

        verify(vision).proceed();
        verify(embedding).proceed();
        verify(reservations, times(1)).reserve(any(), any(), any(), eq(UsageAction.IMAGE_ANALYSIS));
        verify(reservations, times(1)).markAccepted(reservation);
        verify(reservations, times(1)).settle(reservation, null, null, null, true);
    }

    @Test void reindexEmbeddingIsBilledExactlyOnce() throws Throwable {
        ProceedingJoinPoint embedding = joinPoint("vector");

        standalone.execute(UsageAction.IMAGE_ANALYSIS, "standalone-key", "hash",
                () -> providerAspect.pictureIndexEmbedding(embedding));

        verify(embedding, times(1)).proceed();
        verify(reservations, times(1)).reserve(any(), any(), any(), eq(UsageAction.IMAGE_ANALYSIS));
        verify(reservations, times(1)).settle(reservation, null, null, null, true);
        verify(reservations, never()).markUnknown(any(), anyString());
    }

    @Test void standaloneSearchRefusalNeverReachesTheQueryEmbedding() throws Throwable {
        when(admission.acquire(any())).thenReturn(new AdmissionLease(AdmissionDecision.DISABLED, "lease", 0,
                System.currentTimeMillis() + 60_000, null, null, null));
        ProceedingJoinPoint search = joinPoint("hits");

        assertThatThrownBy(() -> standalone.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, "standalone-key", "hash",
                () -> providerAspect.semanticSearch(search)))
                .isInstanceOf(UsageLimitException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                        .isEqualTo(ErrorCode.QUOTA_EXCEEDED.getCode()));

        verify(search, never()).proceed();
        verify(turns, never()).begin(anyLong(), anyString(), anyString());
        verify(reservations, never()).reserve(any(), any(), any(), any());
    }

    @Test void embeddingOutsideItsReservedActionIsRefusedBeforeTheProvider() throws Throwable {
        ProceedingJoinPoint embedding = joinPoint("vector");
        try (UsageStandaloneScope scope = UsageStandaloneScope.open(UsageAction.GALLERY_SEMANTIC_SEARCH)) {
            assertThatThrownBy(() -> providerAspect.pictureIndexEmbedding(embedding))
                    .isInstanceOf(UsageLimitException.class)
                    .satisfies(error -> assertThat(((UsageLimitException) error).details().limitType())
                            .isEqualTo("PAID_ACTION_NOT_RESERVED"));
            verify(embedding, never()).proceed();
            assertThat(scope.providerCallAttempted()).isFalse();
        }
        verifyNoInteractions(reservations);
        verifyNoInteractions(admission);
    }

    @Test void withoutTurnOrStandaloneScopeNoPaidCallIsIssued() throws Throwable {
        ProceedingJoinPoint vision = joinPoint("analysis");
        ProceedingJoinPoint search = joinPoint("hits");
        ProceedingJoinPoint embedding = joinPoint("vector");

        assertThatThrownBy(() -> providerAspect.vision(vision)).isInstanceOf(UsageLimitException.class)
                .satisfies(error -> assertThat(((UsageLimitException) error).details().limitType())
                        .isEqualTo("PAID_ACTION_REQUIRES_TURN"));
        assertThatThrownBy(() -> providerAspect.semanticSearch(search)).isInstanceOf(UsageLimitException.class);
        assertThatThrownBy(() -> providerAspect.pictureIndexEmbedding(embedding)).isInstanceOf(UsageLimitException.class);

        verify(vision, never()).proceed();
        verify(search, never()).proceed();
        verify(embedding, never()).proceed();
        verifyNoInteractions(reservations, admission, turns);
    }

    @Test void turnReservationForImageAnalysisCoversTheIndexEmbeddingWithoutASecondCharge() throws Throwable {
        TurnExecutionContext.set(new TurnExecutionContext(turnId, "user-7:conversation"));
        when(reservations.findByTurnAction(turnId, UsageAction.IMAGE_ANALYSIS)).thenReturn(Optional.of(reservation));
        ProceedingJoinPoint embedding = joinPoint("vector");

        assertThat(providerAspect.pictureIndexEmbedding(embedding)).isEqualTo("vector");

        verify(embedding).proceed();
        verify(reservations, never()).reserve(any(), any(), any(), any());
        verify(reservations, never()).settle(any(), any(), any(), any(), anyBoolean());
        verifyNoInteractions(admission);
    }

    @Test void settledAnalyzeReservationStillCoversItsOwnIndexingStage() throws Throwable {
        TurnExecutionContext.set(new TurnExecutionContext(turnId, "user-7:conversation"));
        when(reservations.findByTurnAction(turnId, UsageAction.IMAGE_ANALYSIS)).thenReturn(Optional.of(
                new UsageReservation(11, USER_ID, turn.conversationId(), turnId, "turn-key",
                        UsageAction.IMAGE_ANALYSIS, 1, 10, "zhipu", "glm-4.5v", "SUCCEEDED", "SETTLED", true)));
        ProceedingJoinPoint embedding = joinPoint("vector");

        assertThat(providerAspect.pictureIndexEmbedding(embedding)).isEqualTo("vector");

        verify(embedding).proceed();
        verify(reservations, never()).reserve(any(), any(), any(), any());
        verify(reservations, never()).settle(any(), any(), any(), any(), anyBoolean());
    }

    @Test void turnWithoutAnAnalyzeReservationStillPaysForTheIndexEmbeddingOnce() throws Throwable {
        TurnExecutionContext.set(new TurnExecutionContext(turnId, "user-7:conversation"));
        when(reservations.findByTurnAction(turnId, UsageAction.IMAGE_ANALYSIS)).thenReturn(Optional.empty());
        when(reservations.reserveForTurn(turnId, UsageAction.IMAGE_ANALYSIS)).thenReturn(reservation);
        ProceedingJoinPoint embedding = joinPoint("vector");

        assertThat(providerAspect.pictureIndexEmbedding(embedding)).isEqualTo("vector");

        verify(embedding).proceed();
        var order = inOrder(admission, reservations);
        order.verify(admission).acquireNested(any());
        order.verify(reservations).reserveForTurn(turnId, UsageAction.IMAGE_ANALYSIS);
        order.verify(reservations).markAccepted(reservation);
        order.verify(reservations).markSucceeded(reservation);
        order.verify(reservations).settle(reservation, null, null, null, true);
        order.verify(admission).release(any());
    }

    @Test void turnSecondaryReservationRejectionNeverReachesTheImageProvider() throws Throwable {
        TurnExecutionContext.set(new TurnExecutionContext(turnId, "user-7:conversation"));
        when(reservations.findByTurnAction(turnId, UsageAction.TEXT_TO_IMAGE)).thenReturn(Optional.empty());
        when(admission.acquireNested(any())).thenReturn(new AdmissionLease(AdmissionDecision.PROVIDER_CONCURRENCY_LIMITED,
                "lease", 0, System.currentTimeMillis() + 1_000, null, null, null));
        ProceedingJoinPoint generate = joinPoint("image");

        assertThatThrownBy(() -> providerAspect.image(generate)).isInstanceOf(UsageLimitException.class)
                .satisfies(error -> assertThat(((UsageLimitException) error).details().limitType())
                        .isEqualTo("PROVIDER_CONCURRENCY_LIMITED"));

        verify(generate, never()).proceed();
        verify(reservations, never()).reserveForTurn(any(), any());
    }

    @Test void turnImageGenerationKeepsUsingItsTurnReservation() throws Throwable {
        TurnExecutionContext.set(new TurnExecutionContext(turnId, "user-7:conversation"));
        var owned = new UsageReservation(12, USER_ID, UUID.randomUUID(), turnId, "turn-key",
                UsageAction.TEXT_TO_IMAGE, 1, 10, "zhipu", "cogview-4", "ACCEPTED", "RESERVED", true);
        when(reservations.findByTurnAction(turnId, UsageAction.TEXT_TO_IMAGE)).thenReturn(Optional.of(owned));
        ProceedingJoinPoint generate = joinPoint("image");

        assertThat(providerAspect.image(generate)).isEqualTo("image");

        verify(generate).proceed();
        verifyNoInteractions(admission);
        verify(reservations, never()).settle(any(), any(), any(), any(), anyBoolean());
    }

    private static ProceedingJoinPoint joinPoint(String result, Object... args) throws Throwable {
        ProceedingJoinPoint call = mock(ProceedingJoinPoint.class);
        when(call.proceed()).thenReturn(result);
        when(call.getArgs()).thenReturn(args.length == 0 ? new Object[]{null} : args);
        return call;
    }
}
