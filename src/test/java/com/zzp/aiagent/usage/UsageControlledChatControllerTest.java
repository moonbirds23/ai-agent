package com.zzp.aiagent.usage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.controller.ChatController;
import com.zzp.aiagent.conversation.ConversationStore;
import com.zzp.aiagent.core.CoreContentSafetyClient;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.chat.ChatRequest;
import com.zzp.aiagent.model.vo.ChatResponseVO;
import com.zzp.aiagent.repository.GalleryPictureRepository;
import com.zzp.aiagent.security.VerifiedIdentity;
import com.zzp.aiagent.service.ChatService;
import com.zzp.aiagent.usage.admission.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UsageControlledChatControllerTest {
    private ChatService provider; private ConversationStore conversations; private UsageTurnTransaction turns;
    private UsageReservationService reservations; private UsageAdmissionService admission; private CoreContentSafetyClient safety;
    private UsageProperties properties; private ChatController controller; private ConversationStore.Turn turn; private UsageReservation reservation;

    @BeforeEach void setup() {
        io.micrometer.context.ContextRegistry.getInstance().registerThreadLocalAccessor(
                com.zzp.aiagent.security.UserExecutionContext.KEY,
                com.zzp.aiagent.security.UserExecutionContext::get,
                com.zzp.aiagent.security.UserExecutionContext::set,
                com.zzp.aiagent.security.UserExecutionContext::clear);
        reactor.core.publisher.Hooks.enableAutomaticContextPropagation();
        provider=mock(ChatService.class);conversations=mock(ConversationStore.class);turns=mock(UsageTurnTransaction.class);
        reservations=mock(UsageReservationService.class);admission=mock(UsageAdmissionService.class);safety=mock(CoreContentSafetyClient.class);
        properties=new UsageProperties();properties.setAllowlistOnly(false);properties.setDailyPlatformBudgetMicros(1000);
        var policy=new UsageProperties.Policy();policy.setDailyQuota(10);policy.setProvider("zhipu");policy.setModel("glm-4-flash");
        properties.getActions().put(UsageAction.TEXT_CHAT,policy);
        controller=new ChatController(provider,mock(GalleryPictureRepository.class),conversations,new ObjectMapper(),turns,reservations,admission,properties);
        ReflectionTestUtils.setField(controller,"contentSafety",safety);
        UUID conversation=UUID.randomUUID(), turnId=UUID.randomUUID();
        turn=new ConversationStore.Turn(turnId,conversation,7,"RUNNING",null);
        reservation=new UsageReservation(1,7,conversation,turnId,"request",UsageAction.TEXT_CHAT,1,10,"zhipu","glm-4-flash","NOT_SENT","RESERVED",true);
        when(conversations.replay(any(),anyString(),anyString())).thenReturn(Optional.empty());
        when(admission.acquire(any())).thenReturn(new AdmissionLease(AdmissionDecision.ALLOWED,"request",System.currentTimeMillis()+1000,0,"u","p","m"));
        when(turns.begin(any(),anyString(),anyString(),eq(UsageAction.TEXT_CHAT))).thenReturn(new UsageTurnTransaction.AcceptedTurn(turn,reservation));
        var servlet=new MockHttpServletRequest();servlet.setAttribute(VerifiedIdentity.ATTRIBUTE,new VerifiedIdentity(7,"token","USER",()->{},java.time.Duration.ofMinutes(1)));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(servlet));
    }
    @AfterEach void cleanup(){
        RequestContextHolder.resetRequestAttributes();
        com.zzp.aiagent.security.UserExecutionContext.clear();
        io.micrometer.context.ContextRegistry.getInstance().removeThreadLocalAccessor(com.zzp.aiagent.security.UserExecutionContext.KEY);
        reactor.core.publisher.Hooks.disableAutomaticContextPropagation();
    }

    @Test void moderationBlockCreatesNoTurnReservationOrProviderCall() {
        doThrow(new BusinessException(ErrorCode.CONTENT_BLOCKED)).when(safety).requireSafeText(any(),any(),any());
        assertThatThrownBy(()->controller.chat(request(),"request")).isInstanceOf(BusinessException.class).hasMessageContaining("不支持");
        verifyNoInteractions(admission,turns,reservations,provider);
    }

    @Test void admissionRejectCreatesNoTurnReservationOrProviderCall() {
        when(admission.acquire(any())).thenReturn(new AdmissionLease(AdmissionDecision.RATE_LIMITED,"request",0,System.currentTimeMillis()+1000,null,null,null));
        assertThatThrownBy(()->controller.chat(request(),"request")).isInstanceOf(UsageLimitException.class)
                .satisfies(error->assertThat(((BusinessException)error).getCode()).isEqualTo(42900));
        verifyNoInteractions(turns,reservations,provider);
    }

    @Test void successfulProviderExecutionSettlesBeforeTurnCompletionAndReleasesLease() {
        ChatResponseVO response=ChatResponseVO.textOnly(turn.key(),"ok");when(provider.chat(any(),anyString())).thenReturn(response);
        controller.chat(request(),"request");
        var order=inOrder(safety,admission,turns,reservations,provider,conversations);
        order.verify(safety).requireSafeText(any(),any(),any());order.verify(admission).acquire(any());order.verify(turns).begin(any(),any(),any(),any());
        order.verify(reservations).markAccepted(reservation);order.verify(provider).chat(any(),anyString());order.verify(reservations).markSucceeded(reservation);
        order.verify(reservations).settle(eq(reservation),isNull(),isNull(),isNull(),eq(true));order.verify(conversations).complete(eq(turn),any(),any());
        verify(admission).release(any());
    }

    @Test void concurrentWinnerResultIsReplayedWithoutSecondProviderCallOrLeaseLeak() {
        var result=ChatResponseVO.textOnly(turn.key(),"winner");
        var completed=new ConversationStore.Turn(turn.id(),turn.conversationId(),turn.owner(),"SUCCEEDED",result);
        when(turns.begin(any(),anyString(),anyString(),eq(UsageAction.TEXT_CHAT)))
                .thenReturn(new UsageTurnTransaction.AcceptedTurn(completed,null));
        assertThat(controller.chat(request(),"request").getData()).isEqualTo(result);
        verifyNoInteractions(provider,reservations);
        verify(admission).release(any());
    }

    @Test void concurrentWinnerResultIsReplayedToSseWithoutSecondProviderCallOrLeaseLeak() {
        var result=ChatResponseVO.textOnly(turn.key(),"winner");
        var completed=new ConversationStore.Turn(turn.id(),turn.conversationId(),turn.owner(),"SUCCEEDED",result);
        when(turns.begin(any(),anyString(),anyString(),eq(UsageAction.TEXT_CHAT)))
                .thenReturn(new UsageTurnTransaction.AcceptedTurn(completed,null));
        assertThat(controller.chatStream(request(),"request").collectList().block()).hasSize(2)
                .extracting(com.zzp.aiagent.model.vo.StreamEventVO::type).containsExactly("started","completed");
        verifyNoInteractions(provider,reservations);
        verify(admission).release(any());
    }

    @Test void acceptedProviderTimeoutIsHeldForReconciliationAndNeverRefunded() {
        when(provider.chat(any(),anyString())).thenThrow(new CompletionException(new TimeoutException("unknown outcome")));
        assertThatThrownBy(()->controller.chat(request(),"request")).isInstanceOf(CompletionException.class);
        verify(reservations).markAccepted(reservation);
        verify(reservations).markUnknown(reservation,"PROVIDER_RESULT_UNKNOWN");
        verify(reservations,never()).release(any(),anyString());
        verify(admission).release(any());
    }

    @Test void cancellingSseObserverDoesNotCancelAcceptedProviderAndLaterCompletionSettles() {
        reactor.core.publisher.Sinks.Many<com.zzp.aiagent.model.vo.StreamEventVO> upstream=
                reactor.core.publisher.Sinks.many().unicast().onBackpressureBuffer();
        when(provider.chatStream(any(),anyString())).thenReturn(upstream.asFlux());
        assertThat(controller.chatStream(request(),"request").take(1).blockLast()).isNotNull();

        upstream.tryEmitNext(com.zzp.aiagent.model.vo.StreamEventVO.done(turn.key(),ChatResponseVO.textOnly(turn.key(),"ok")));
        upstream.tryEmitComplete();

        verify(reservations,timeout(2000)).settle(eq(reservation),isNull(),isNull(),isNull(),eq(true));
        verify(conversations,timeout(2000)).complete(eq(turn),any(),any());
        verify(admission,timeout(2000)).release(any());
    }

    private ChatRequest request(){return new ChatRequest("safe",null,false,null,null,"chat",null,false,null,null,false);}
}
