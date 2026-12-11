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
import java.util.Set;
import java.util.concurrent.Callable;

/** Adds a separately budgeted action immediately before a paid tool/provider call. */
@Service
@Profile("!test")
@RequiredArgsConstructor
public class UsageSecondaryActionService {
    static final Set<Integer> EXPLICIT_UNBILLED_REJECTIONS=Set.of(
            ErrorCode.AI_AUTH_FAILED.getCode(),ErrorCode.AI_RATE_LIMIT.getCode(),
            ErrorCode.AI_MODEL_UNAVAILABLE.getCode(),ErrorCode.IMAGE_PROVIDER_REJECTED.getCode(),
            ErrorCode.IMAGE_PROVIDER_AUTH_FAILED.getCode(),ErrorCode.IMAGE_PROVIDER_RATE_LIMITED.getCode(),
            ErrorCode.IMAGE_PROVIDER_FAILED.getCode());
    private final UsageReservationService reservations;
    private final UsageAdmissionService admission;
    private final UsageProperties properties;

    public <T> T execute(UsageAction action, Callable<T> providerCall) {
        TurnExecutionContext turn=TurnExecutionContext.get();
        if(turn==null) return executeWithoutTurn(action,providerCall);
        var existing=reservations.findByTurnAction(turn.id(),action);
        // The controller owns the primary reservation. The secondary layer must neither
        // duplicate nor prematurely settle it.
        if(existing.isPresent()){
            UsageReservation value=existing.get();
            if("RESERVED".equals(value.status()) && Set.of("NOT_SENT","ACCEPTED").contains(value.providerExecutionState()))
                return call(providerCall);
            throw new UsageLimitException(ErrorCode.CONFLICT_ERROR,"ACTION_ALREADY_TERMINAL",false,null,true,
                    "本轮该付费动作已执行，请查询原 turn");
        }

        long userId=UserExecutionContext.requireFreshUserId();
        UsageProperties.Policy policy=properties.policy(action);
        String leaseId="turn:"+turn.id()+":"+action.name();
        AdmissionLease lease=admission.acquireNested(new AdmissionRequest(userId,action,policy.getProvider(),policy.getModel(),leaseId,true));
        if(!lease.allowed()) throw limited(lease);
        UsageReservation reservation;
        try{reservation=reservations.reserveForTurn(turn.id(),action);}
        catch(RuntimeException failure){admission.release(lease);throw failure;}
        try{
            UserExecutionContext.requireFreshUserId();
            reservations.markAccepted(reservation);
            T result=call(providerCall);
            reservations.markSucceeded(reservation);
            reservations.settle(reservation,null,null,null,true);
            return result;
        }catch(RuntimeException failure){
            if(isTimeout(failure)) reservations.markUnknown(reservation,"SECONDARY_PROVIDER_RESULT_UNKNOWN");
            else if(failure instanceof BusinessException business && EXPLICIT_UNBILLED_REJECTIONS.contains(business.getCode())){
                reservations.markFailed(reservation);reservations.release(reservation,"SECONDARY_PROVIDER_REJECTED_UNBILLED");
            }else reservations.markUnknown(reservation,"SECONDARY_PROVIDER_OUTCOME_UNPROVEN");
            throw failure;
        }finally{admission.release(lease);}
    }

    /**
     * The picture-vector embedding is the indexing stage of {@link UsageAction#IMAGE_ANALYSIS}.
     * When the accepted turn already paid for that action - including the analyze flow whose
     * primary reservation was created by the controller - the embedding rides on that reservation
     * and is never charged a second time. A settled reservation still covers the indexing stage of
     * its own execution, so the post-analysis index write is not blocked as a terminal action.
     * Without such a reservation the index stage is charged like any other secondary action.
     */
    public <T> T executeIndexEmbedding(Callable<T> providerCall) {
        TurnExecutionContext turn=TurnExecutionContext.get();
        if(turn!=null && reservations.findByTurnAction(turn.id(),UsageAction.IMAGE_ANALYSIS).isPresent())
            return call(providerCall);
        return execute(UsageAction.IMAGE_ANALYSIS,providerCall);
    }

    private <T> T executeWithoutTurn(UsageAction action,Callable<T> providerCall) {
        UsageStandaloneScope scope=UsageStandaloneScope.current();
        if(scope==null) throw new UsageLimitException(ErrorCode.USAGE_RESERVATION_FAILED,
                "PAID_ACTION_REQUIRES_TURN",false,null,true,"付费 AI 操作必须属于已受理的 turn 或已预占的独立请求");
        // The standalone owner already holds exactly one reservation for this request. Anything
        // outside its action was never paid for and must not reach the provider.
        if(!scope.covers(action)) throw new UsageLimitException(ErrorCode.USAGE_RESERVATION_FAILED,
                "PAID_ACTION_NOT_RESERVED",false,null,false,"该付费动作未包含在本次已受理的额度预占中: "+action);
        scope.markProviderCallAttempted();
        return call(providerCall);
    }

    private static <T>T call(Callable<T> work){try{return work.call();}catch(RuntimeException e){throw e;}catch(Exception e){throw new RuntimeException(e);}}
    private static boolean isTimeout(Throwable error){
        for(Throwable value=error;value!=null;value=value.getCause())if(value instanceof java.util.concurrent.TimeoutException)return true;
        return false;
    }
    private static UsageLimitException limited(AdmissionLease lease){
        ErrorCode code=lease.decision()==AdmissionDecision.DEPENDENCY_UNAVAILABLE?ErrorCode.DEPENDENCY_UNAVAILABLE:
                lease.decision()==AdmissionDecision.DISABLED?ErrorCode.QUOTA_EXCEEDED:ErrorCode.CONCURRENCY_LIMITED;
        Instant retry=lease.retryAtMillis()>0?Instant.ofEpochMilli(lease.retryAtMillis()):null;
        return new UsageLimitException(code,lease.decision().name(),retry!=null,retry,false,"该付费 AI 动作暂未获准");
    }
}
