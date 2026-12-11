package com.zzp.aiagent.usage;

import com.zzp.aiagent.conversation.TurnExecutionContext;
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

class UsageSecondaryActionServiceTest {
    private UsageReservationService reservations;
    private UsageAdmissionService admission;
    private UsageSecondaryActionService service;
    private UsageReservation reservation;
    private UUID turnId;

    @BeforeEach void setup(){
        reservations=mock(UsageReservationService.class);admission=mock(UsageAdmissionService.class);
        var properties=new UsageProperties();var policy=new UsageProperties.Policy();
        policy.setProvider("zhipu");policy.setModel("cogview-4");
        properties.getActions().put(UsageAction.TEXT_TO_IMAGE,policy);
        service=new UsageSecondaryActionService(reservations,admission,properties);
        turnId=UUID.randomUUID();
        TurnExecutionContext.set(new TurnExecutionContext(turnId,"user-7:"+UUID.randomUUID()));
        UserExecutionContext.set(new VerifiedIdentity(7,"token",()->{}));
        reservation=new UsageReservation(2,7,UUID.randomUUID(),turnId,"key",UsageAction.TEXT_TO_IMAGE,
                1,60_000,"zhipu","cogview-4","NOT_SENT","RESERVED",true);
        when(reservations.findByTurnAction(turnId,UsageAction.TEXT_TO_IMAGE)).thenReturn(Optional.empty());
        when(admission.acquireNested(any())).thenReturn(new AdmissionLease(AdmissionDecision.ALLOWED,"lease",
                System.currentTimeMillis()+1000,0,"u","p","m"));
        when(reservations.reserveForTurn(turnId,UsageAction.TEXT_TO_IMAGE)).thenReturn(reservation);
    }
    @AfterEach void cleanup(){TurnExecutionContext.clear();UserExecutionContext.clear();}

    @Test void createsAndSettlesSecondaryReservationImmediatelyAroundProvider(){
        assertThat(service.execute(UsageAction.TEXT_TO_IMAGE,()->"image")).isEqualTo("image");
        var order=inOrder(admission,reservations);
        order.verify(admission).acquireNested(any());order.verify(reservations).reserveForTurn(turnId,UsageAction.TEXT_TO_IMAGE);
        order.verify(reservations).markAccepted(reservation);order.verify(reservations).markSucceeded(reservation);
        order.verify(reservations).settle(reservation,null,null,null,true);order.verify(admission).release(any());
    }

    @Test void existingPrimaryReservationIsOwnedByControllerAndNotDoubleSettled(){
        when(reservations.findByTurnAction(turnId,UsageAction.TEXT_TO_IMAGE)).thenReturn(Optional.of(
                new UsageReservation(1,7,UUID.randomUUID(),turnId,"key",UsageAction.TEXT_TO_IMAGE,1,60_000,
                        "zhipu","cogview-4","ACCEPTED","RESERVED",true)));
        assertThat(service.execute(UsageAction.TEXT_TO_IMAGE,()->"image")).isEqualTo("image");
        verifyNoInteractions(admission);verify(reservations,never()).settle(any(),any(),any(),any(),anyBoolean());
    }

    @Test void acceptedTimeoutBecomesUnknownAndIsNotRefunded(){
        assertThatThrownBy(()->service.execute(UsageAction.TEXT_TO_IMAGE,
                ()->{throw new CompletionException(new TimeoutException("lost"));})).isInstanceOf(CompletionException.class);
        verify(reservations).markUnknown(reservation,"SECONDARY_PROVIDER_RESULT_UNKNOWN");
        verify(reservations,never()).release(any(),anyString());verify(admission).release(any());
    }

    @Test void rejectedAdmissionNeverCreatesReservationOrCallsProvider(){
        when(admission.acquireNested(any())).thenReturn(new AdmissionLease(AdmissionDecision.RATE_LIMITED,"lease",0,
                System.currentTimeMillis()+1000,null,null,null));
        var called=new AtomicBoolean();
        assertThatThrownBy(()->service.execute(UsageAction.TEXT_TO_IMAGE,()->{called.set(true);return "bad";}))
                .isInstanceOf(UsageLimitException.class);
        assertThat(called).isFalse();verify(reservations,never()).reserveForTurn(any(),any());
    }
}
