package com.zzp.aiagent.usage;

import com.zzp.aiagent.conversation.TurnExecutionContext;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.security.UserExecutionContext;
import com.zzp.aiagent.usage.admission.*;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.concurrent.Callable;

/**
 * Paid execution that is not part of an accepted chat turn (standalone semantic search, standalone
 * picture analysis, reindex).
 *
 * <p>Ordering is identical to the turn-scoped secondary reservation: content/business gates first,
 * then Redis admission, then the PostgreSQL reservation, then the provider. Everything is
 * fail-closed: if admission or the reservation is refused, {@code work} is never invoked, so no
 * provider request (and no embedding) can be issued without a reservation.
 *
 * <p>Exactly-once accounting:
 * <ul>
 *   <li>One request key maps to at most one accepted turn, so a repeated idempotency key is
 *       rejected before any provider call.</li>
 *   <li>The reservation is settled only when at least one covered provider/embedding call was
 *       actually issued; a flow that never reached the provider is released without a charge.</li>
 * </ul>
 */
@Service
@Profile("!test")
@RequiredArgsConstructor
public class UsageStandaloneActionService {
    private final UsageReservationService reservations;
    private final UsageAdmissionService admission;
    private final UsageProperties properties;
    private final UsageStandaloneTurnStore turns;

    public <T> T execute(UsageAction action, String requestKey, String requestHash, Callable<T> work) {
        if (TurnExecutionContext.get() != null) {
            // Inside an accepted turn the turn-scoped accounting owns this execution: the primary
            // reservation comes from the controller and secondary actions are applied by
            // UsageSecondaryActionService. Creating a second reservation here would double charge.
            return call(work);
        }
        long userId = UserExecutionContext.requireFreshUserId();
        var previous = turns.find(userId, requestKey);
        if (previous.isPresent()) throw replayed(previous.get(), requestHash);

        UsageProperties.Policy policy = properties.policy(action);
        AdmissionLease lease = admission.acquire(new AdmissionRequest(userId, action,
                policy.getProvider(), policy.getModel(), "standalone:" + userId + ":" + action + ":" + requestKey, true));
        if (!lease.allowed()) throw limited(lease);

        UsageStandaloneTurnStore.TurnRef turn;
        try {
            turn = turns.begin(userId, requestKey, requestHash);
        } catch (RuntimeException failure) {
            admission.release(lease);
            throw failure;
        }
        UsageReservation reservation;
        try {
            reservation = reservations.reserve(turn.conversationId(), turn.turnId(), requestKey, action);
        } catch (RuntimeException failure) {
            admission.release(lease);
            turns.terminate(turn, false);
            throw failure;
        }

        UsageStandaloneScope scope = UsageStandaloneScope.open(action);
        try {
            UserExecutionContext.requireFreshUserId();
            reservations.markAccepted(reservation);
            T result = call(work);
            if (scope.providerCallAttempted()) {
                reservations.markSucceeded(reservation);
                reservations.settle(reservation, null, null, null, true);
            } else {
                // The flow never reached a covered provider call (cached result, authorization
                // failure, empty query): release instead of charging for work that never ran.
                reservations.markFailed(reservation);
                reservations.release(reservation, "STANDALONE_PROVIDER_NOT_CALLED");
            }
            turns.terminate(turn, true);
            return result;
        } catch (RuntimeException failure) {
            if (!scope.providerCallAttempted()) {
                reservations.markFailed(reservation);
                reservations.release(reservation, "STANDALONE_PROVIDER_NOT_SENT");
            } else if (isTimeout(failure)) {
                reservations.markUnknown(reservation, "STANDALONE_PROVIDER_RESULT_UNKNOWN");
            } else if (failure instanceof BusinessException business
                    && UsageSecondaryActionService.EXPLICIT_UNBILLED_REJECTIONS.contains(business.getCode())) {
                reservations.markFailed(reservation);
                reservations.release(reservation, "STANDALONE_PROVIDER_REJECTED_UNBILLED");
            } else {
                reservations.markUnknown(reservation, "STANDALONE_PROVIDER_OUTCOME_UNPROVEN");
            }
            turns.terminate(turn, false);
            throw failure;
        } finally {
            scope.close();
            admission.release(lease);
        }
    }

    private static <T> T call(Callable<T> work) {
        try {
            return work.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static UsageLimitException replayed(UsageStandaloneTurnStore.ExecutedTurn previous, String requestHash) {
        if (previous.requestHash() == null || !previous.requestHash().equals(requestHash)) {
            return new UsageLimitException(ErrorCode.CONFLICT_ERROR, "IDEMPOTENCY_KEY_REUSED", false, null, true,
                    "该幂等键已用于内容不同的请求，请使用新的幂等键");
        }
        // A request key identifies one provider execution forever. The result cannot be replayed
        // here, so a repeat is refused instead of silently re-calling a paid provider.
        return new UsageLimitException(ErrorCode.CONFLICT_ERROR, "STANDALONE_ACTION_ALREADY_EXECUTED", false, null, true,
                "该请求已执行，重复提交不会再次调用付费能力；如确需重新执行请使用新的幂等键");
    }

    private static boolean isTimeout(Throwable error) {
        for (Throwable value = error; value != null; value = value.getCause()) {
            if (value instanceof java.util.concurrent.TimeoutException) return true;
        }
        return false;
    }

    private static UsageLimitException limited(AdmissionLease lease) {
        ErrorCode code = lease.decision() == AdmissionDecision.DEPENDENCY_UNAVAILABLE ? ErrorCode.DEPENDENCY_UNAVAILABLE
                : lease.decision() == AdmissionDecision.DISABLED ? ErrorCode.QUOTA_EXCEEDED
                : ErrorCode.CONCURRENCY_LIMITED;
        Instant retry = lease.retryAtMillis() > 0 ? Instant.ofEpochMilli(lease.retryAtMillis()) : null;
        return new UsageLimitException(code, lease.decision().name(), retry != null, retry, false, "该付费 AI 动作暂未获准");
    }
}
