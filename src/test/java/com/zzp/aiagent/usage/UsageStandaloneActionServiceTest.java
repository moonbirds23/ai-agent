package com.zzp.aiagent.usage;

import com.zzp.aiagent.conversation.TurnExecutionContext;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.security.UserExecutionContext;
import com.zzp.aiagent.security.VerifiedIdentity;
import com.zzp.aiagent.usage.admission.*;
import org.junit.jupiter.api.*;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Non-turn (standalone) paid execution: exactly one reservation, admitted before the provider,
 * settled once, and never a provider call when admission or quota refuses.
 */
class UsageStandaloneActionServiceTest {
    private static final long USER_ID = 7L;

    private UsageReservationService reservations;
    private UsageAdmissionService admission;
    private UsageStandaloneTurnStore turns;
    private UsageStandaloneActionService service;
    private UsageReservation reservation;
    private UsageStandaloneTurnStore.TurnRef turn;
    private String key;

    @BeforeEach void setup() {
        reservations = mock(UsageReservationService.class);
        admission = mock(UsageAdmissionService.class);
        turns = mock(UsageStandaloneTurnStore.class);
        var properties = new UsageProperties();
        properties.setAllowlistOnly(false);
        properties.setDailyPlatformBudgetMicros(1_000_000);
        var policy = new UsageProperties.Policy();
        policy.setDailyQuota(10);
        policy.setProvider("zhipu");
        policy.setModel("embedding-2");
        properties.getActions().put(UsageAction.GALLERY_SEMANTIC_SEARCH, policy);
        properties.getActions().put(UsageAction.IMAGE_ANALYSIS, policy);
        service = new UsageStandaloneActionService(reservations, admission, properties, turns);

        UserExecutionContext.set(new VerifiedIdentity(USER_ID, "token", () -> {}));
        key = UsageStandaloneTurnStore.REQUEST_KEY_PREFIX + UsageAction.GALLERY_SEMANTIC_SEARCH + ":auto:" + UUID.randomUUID();
        turn = new UsageStandaloneTurnStore.TurnRef(UUID.randomUUID(), UUID.randomUUID());
        reservation = new UsageReservation(9, USER_ID, turn.conversationId(), turn.turnId(), key,
                UsageAction.GALLERY_SEMANTIC_SEARCH, 1, 10, "zhipu", "embedding-2", "NOT_SENT", "RESERVED", true);
        when(turns.find(USER_ID, key)).thenReturn(Optional.empty());
        when(turns.begin(USER_ID, key, "hash")).thenReturn(turn);
        when(admission.acquire(any())).thenReturn(allowed());
        when(reservations.reserve(turn.conversationId(), turn.turnId(), key, UsageAction.GALLERY_SEMANTIC_SEARCH))
                .thenReturn(reservation);
    }

    @AfterEach void cleanup() {
        for (UsageStandaloneScope scope = UsageStandaloneScope.current(); scope != null; scope = UsageStandaloneScope.current()) {
            scope.close();
        }
        UserExecutionContext.clear();
        TurnExecutionContext.clear();
    }

    @Test void standaloneExecutionAdmitsReservesSettlesOnceAndReleasesEveryHandle() {
        var providerCalled = new AtomicBoolean();
        String result = service.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, key, "hash", () -> {
            providerCalled.set(true);
            UsageStandaloneScope.current().markProviderCallAttempted();
            return "hits";
        });

        assertThat(result).isEqualTo("hits");
        assertThat(providerCalled).isTrue();
        var order = inOrder(admission, turns, reservations);
        order.verify(admission).acquire(argThat((AdmissionRequest request) ->
                request.userId() == USER_ID && request.action() == UsageAction.GALLERY_SEMANTIC_SEARCH && request.paidRequest()));
        order.verify(turns).begin(USER_ID, key, "hash");
        order.verify(reservations).reserve(turn.conversationId(), turn.turnId(), key, UsageAction.GALLERY_SEMANTIC_SEARCH);
        order.verify(reservations).markAccepted(reservation);
        order.verify(reservations).markSucceeded(reservation);
        order.verify(reservations).settle(reservation, null, null, null, true);
        order.verify(turns).terminate(turn, true);
        order.verify(admission).release(any());
        verify(reservations, never()).release(any(), anyString());
        verify(reservations, never()).markUnknown(any(), anyString());
        assertThat(UsageStandaloneScope.current()).isNull();
    }

    @Test void quotaRefusalNeverTouchesTurnReservationOrProvider() {
        when(admission.acquire(any())).thenReturn(new AdmissionLease(AdmissionDecision.DISABLED, "lease", 0,
                System.currentTimeMillis() + 60_000, null, null, null));
        var providerCalled = new AtomicBoolean();
        assertThatThrownBy(() -> service.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, key, "hash", () -> {
            providerCalled.set(true);
            return "hits";
        })).isInstanceOf(UsageLimitException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode()).isEqualTo(ErrorCode.QUOTA_EXCEEDED.getCode()));

        assertThat(providerCalled).isFalse();
        verify(turns, never()).begin(anyLong(), anyString(), anyString());
        verify(reservations, never()).reserve(any(), any(), any(), any());
        assertThat(UsageStandaloneScope.current()).isNull();
    }

    @Test void redisUnavailableFailsClosedWithDependencyUnavailable() {
        when(admission.acquire(any())).thenReturn(new AdmissionLease(AdmissionDecision.DEPENDENCY_UNAVAILABLE, "lease", 0,
                0, null, null, null));
        var providerCalled = new AtomicBoolean();
        assertThatThrownBy(() -> service.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, key, "hash", () -> {
            providerCalled.set(true);
            return "hits";
        })).isInstanceOf(UsageLimitException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                        .isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE.getCode()));

        assertThat(providerCalled).isFalse();
        verify(reservations, never()).reserve(any(), any(), any(), any());
    }

    @Test void reservationRefusalReleasesLeaseTerminalisesTurnAndNeverCallsProvider() {
        when(reservations.reserve(any(), any(), any(), any())).thenThrow(new UsageLimitException(
                ErrorCode.QUOTA_EXCEEDED, "DAILY_GALLERY_SEMANTIC_SEARCH", false, null, false, "当日 AI 额度已用尽"));
        var providerCalled = new AtomicBoolean();
        assertThatThrownBy(() -> service.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, key, "hash", () -> {
            providerCalled.set(true);
            return "hits";
        })).isInstanceOf(UsageLimitException.class);

        assertThat(providerCalled).isFalse();
        verify(turns).terminate(turn, false);
        verify(admission).release(any());
        verify(reservations, never()).markAccepted(any());
        verify(reservations, never()).settle(any(), any(), any(), any(), anyBoolean());
    }

    @Test void repeatedRequestKeyIsRefusedBeforeAdmissionReservationOrProvider() {
        when(turns.find(USER_ID, key)).thenReturn(Optional.of(
                new UsageStandaloneTurnStore.ExecutedTurn(turn.turnId(), "hash", "SUCCEEDED")));
        var providerCalled = new AtomicBoolean();
        assertThatThrownBy(() -> service.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, key, "hash", () -> {
            providerCalled.set(true);
            return "hits";
        })).isInstanceOf(UsageLimitException.class)
                .satisfies(error -> assertThat(((UsageLimitException) error).details().limitType())
                        .isEqualTo("STANDALONE_ACTION_ALREADY_EXECUTED"));

        assertThat(providerCalled).isFalse();
        verifyNoInteractions(admission);
        verify(reservations, never()).reserve(any(), any(), any(), any());
        verify(reservations, never()).settle(any(), any(), any(), any(), anyBoolean());
        verify(turns, never()).begin(anyLong(), anyString(), anyString());
    }

    @Test void sameKeyWithDifferentContentIsRejectedWithoutCallingProvider() {
        when(turns.find(USER_ID, key)).thenReturn(Optional.of(
                new UsageStandaloneTurnStore.ExecutedTurn(turn.turnId(), "other-hash", "SUCCEEDED")));
        assertThatThrownBy(() -> service.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, key, "hash", () -> "hits"))
                .isInstanceOf(UsageLimitException.class)
                .satisfies(error -> assertThat(((UsageLimitException) error).details().limitType())
                        .isEqualTo("IDEMPOTENCY_KEY_REUSED"));
        verifyNoInteractions(admission);
        verify(turns, never()).begin(anyLong(), anyString(), anyString());
        verify(reservations, never()).reserve(any(), any(), any(), any());
    }

    @Test void flowThatNeverReachedTheProviderIsReleasedInsteadOfCharged() {
        String result = service.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, key, "hash", () -> "cached");

        assertThat(result).isEqualTo("cached");
        verify(reservations).markFailed(reservation);
        verify(reservations).release(reservation, "STANDALONE_PROVIDER_NOT_CALLED");
        verify(reservations, never()).settle(any(), any(), any(), any(), anyBoolean());
        verify(reservations, never()).markSucceeded(any());
        verify(turns).terminate(turn, true);
        verify(admission).release(any());
    }

    @Test void failureBeforeTheProviderCallIsReleasedAndTheTurnTerminated() {
        assertThatThrownBy(() -> service.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, key, "hash", () -> {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        })).isInstanceOf(BusinessException.class);

        verify(reservations).markFailed(reservation);
        verify(reservations).release(reservation, "STANDALONE_PROVIDER_NOT_SENT");
        verify(reservations, never()).markUnknown(any(), anyString());
        verify(turns).terminate(turn, false);
        verify(admission).release(any());
    }

    @Test void providerTimeoutAfterTheCallIsUnknownAndNeverRefunded() {
        assertThatThrownBy(() -> service.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, key, "hash", () -> {
            UsageStandaloneScope.current().markProviderCallAttempted();
            throw new CompletionException(new TimeoutException("lost"));
        })).isInstanceOf(CompletionException.class);

        verify(reservations).markUnknown(reservation, "STANDALONE_PROVIDER_RESULT_UNKNOWN");
        verify(reservations, never()).release(any(), anyString());
        verify(turns).terminate(turn, false);
        verify(admission).release(any());
    }

    @Test void explicitProviderRejectionAfterTheCallIsRefunded() {
        assertThatThrownBy(() -> service.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, key, "hash", () -> {
            UsageStandaloneScope.current().markProviderCallAttempted();
            throw new BusinessException(ErrorCode.AI_RATE_LIMIT);
        })).isInstanceOf(BusinessException.class);

        verify(reservations).markFailed(reservation);
        verify(reservations).release(reservation, "STANDALONE_PROVIDER_REJECTED_UNBILLED");
        verify(turns).terminate(turn, false);
    }

    @Test void acceptedTurnStillOwnsTheAccountingSoNoStandaloneReservationIsCreated() {
        UUID turnId = UUID.randomUUID();
        TurnExecutionContext.set(new TurnExecutionContext(turnId, "user-7:conversation"));
        try {
            String result = service.execute(UsageAction.GALLERY_SEMANTIC_SEARCH, key, "hash", () -> "turn-result");
            assertThat(result).isEqualTo("turn-result");
            verifyNoInteractions(turns);
            verifyNoInteractions(admission);
            verifyNoInteractions(reservations);
            assertThat(UsageStandaloneScope.current()).isNull();
        } finally {
            TurnExecutionContext.clear();
        }
    }

    private static AdmissionLease allowed() {
        return new AdmissionLease(AdmissionDecision.ALLOWED, "lease", System.currentTimeMillis() + 1_000, 0,
                "user-lease", "provider-lease", "member");
    }
}
