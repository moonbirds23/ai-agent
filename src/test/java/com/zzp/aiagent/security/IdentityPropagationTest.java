package com.zzp.aiagent.security;

import com.zzp.aiagent.controller.ChatController;
import com.zzp.aiagent.model.dto.chat.ChatRequest;
import com.zzp.aiagent.model.vo.StreamEventVO;
import com.zzp.aiagent.service.ChatService;
import io.micrometer.context.ContextRegistry;
import org.junit.jupiter.api.*;
import org.springframework.core.task.support.ContextPropagatingTaskDecorator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.*;
import reactor.core.publisher.*;
import reactor.core.scheduler.Schedulers;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class IdentityPropagationTest {
    private ChatController controller(ChatService service,CoreIdentityClient client,com.zzp.aiagent.repository.GalleryPictureRepository pictures){
        var store=mock(com.zzp.aiagent.conversation.ConversationStore.class);
        when(store.begin(any(),anyString(),anyString())).thenAnswer(call->new com.zzp.aiagent.conversation.ConversationStore.Turn(
                UUID.randomUUID(),UUID.fromString(call.getArgument(0)),UserExecutionContext.requireUserId(),"RUNNING",null));
        return new ChatController(service,pictures,store,new com.fasterxml.jackson.databind.ObjectMapper());
    }
    private ChatController controller(ChatService service, com.zzp.aiagent.repository.GalleryPictureRepository pictures,
                                      com.zzp.aiagent.core.CoreContentSafetyClient safety) {
        ChatController controller=controller(service,mock(CoreIdentityClient.class),pictures);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"contentSafety",safety);
        return controller;
    }
    @BeforeEach void setup() {
        ContextRegistry.getInstance().registerThreadLocalAccessor(UserExecutionContext.KEY,
                UserExecutionContext::get,UserExecutionContext::set,UserExecutionContext::clear);
        Hooks.enableAutomaticContextPropagation();
    }
    @AfterEach void cleanup() {
        UserExecutionContext.clear();RequestContextHolder.resetRequestAttributes();
        ContextRegistry.getInstance().removeThreadLocalAccessor(UserExecutionContext.KEY);
        Hooks.disableAutomaticContextPropagation();
    }
    private VerifiedIdentity identity(long id,AtomicBoolean active) {
        return new VerifiedIdentity(id,"test-token-"+id,()->{if(!active.get())throw new LoginFailure(401);});
    }
    @Test void ownerBindingRejectsForeignConversationAndRevalidatesRevocation() {
        var active=new AtomicBoolean(true);
        try(var scope=UserExecutionContext.open(identity(10,active))) {
            UserExecutionContext.requireConversation("user-10:"+UUID.randomUUID());
            assertThatThrownBy(()->UserExecutionContext.requireConversation("user-11:"+UUID.randomUUID())).isInstanceOf(LoginFailure.class);
            assertThatThrownBy(()->UserExecutionContext.requireConversation("unowned")).isInstanceOf(LoginFailure.class);
            active.set(false);
            assertThatThrownBy(UserExecutionContext::requireUserId).isInstanceOf(LoginFailure.class);
        }
        assertThat(UserExecutionContext.get()).isNull();
    }
    @Test void executorCapturesIdentityAndRestoresWorkerState() throws Exception {
        try(var pool=Executors.newSingleThreadExecutor()) {
            var task=new CompletableFuture<Long>();
            Runnable decorated;
            try(var scope=UserExecutionContext.open(identity(42,new AtomicBoolean(true)))) {
                decorated=new ContextPropagatingTaskDecorator().decorate(()->task.complete(UserExecutionContext.requireUserId()));
            }
            pool.submit(decorated).get(5,TimeUnit.SECONDS);
            assertThat(task.get()).isEqualTo(42);
            assertThat(pool.submit(UserExecutionContext::get).get()).isNull();
        }
    }
    private Flux<StreamEventVO> stream(ChatController controller,VerifiedIdentity identity,String uuid) {
        var request=new MockHttpServletRequest();request.setAttribute(VerifiedIdentity.ATTRIBUTE,identity);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try { return controller.chatStream(new ChatRequest("hello",uuid,null,null,null,"chat",null,false,null,null,false)); }
        finally { RequestContextHolder.resetRequestAttributes(); }
    }
    @Test void overlappingStreamsCarryDistinctIdentityAfterRequestThreadEnds() {
        var service=mock(ChatService.class);var client=mock(CoreIdentityClient.class);
        when(service.chatStream(any(),anyString())).thenAnswer(inv -> Flux.defer(()->{
            long owner=UserExecutionContext.requireUserId();
            assertThat(inv.<String>getArgument(1)).startsWith("user-"+owner+":");
            assertThat(inv.<ChatRequest>getArgument(0).chatId()).isEqualTo(inv.<String>getArgument(1));
            return Flux.just(StreamEventVO.token("owner-"+owner));
        }).subscribeOn(Schedulers.boundedElastic()));
        var controller=controller(service,client,mock(com.zzp.aiagent.repository.GalleryPictureRepository.class));String uuid=UUID.randomUUID().toString();
        var a=stream(controller,identity(10,new AtomicBoolean(true)),uuid);
        var b=stream(controller,identity(11,new AtomicBoolean(true)),uuid);
        assertThat(Flux.merge(a,b).filter(e->e.content()!=null).map(StreamEventVO::content).collectList().block(Duration.ofSeconds(5)))
                .containsExactlyInAnyOrder("owner-10","owner-11");
        assertThat(UserExecutionContext.get()).isNull();
    }
    @Test void foreignExplicitReferencesAreRejectedBeforeModelInBothPaths() {
        var service=mock(ChatService.class);var client=mock(CoreIdentityClient.class);
        var pictures=mock(com.zzp.aiagent.repository.GalleryPictureRepository.class);
        when(pictures.findByIds(List.of(99L))).thenReturn(List.of());
        var controller=controller(service,client,pictures);
        var request=new MockHttpServletRequest();request.setAttribute(VerifiedIdentity.ATTRIBUTE,identity(10,new AtomicBoolean(true)));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var body=new ChatRequest("reference",UUID.randomUUID().toString(),null,null,null,"chat",List.of(99L),false,null,null,false);
        assertThatThrownBy(()->controller.chat(body)).isInstanceOfSatisfying(com.zzp.aiagent.exception.BusinessException.class,
                error->assertThat(error.getCode()).isEqualTo(40400));
        assertThatThrownBy(()->controller.chatStream(body)).isInstanceOfSatisfying(com.zzp.aiagent.exception.BusinessException.class,
                error->assertThat(error.getCode()).isEqualTo(40400));
        verifyNoInteractions(service);
    }
    @Test void disabledIdentityStopsLaterStreamEvents() {
        var service=mock(ChatService.class);var client=mock(CoreIdentityClient.class);
        AtomicBoolean active=new AtomicBoolean(true);var identity=identity(10,active);
        when(client.verify(identity.token())).thenAnswer(inv->{identity.revalidate();return identity;});
        when(service.chatStream(any(),anyString())).thenReturn(Flux.concat(
                Flux.just(StreamEventVO.token("before-disable")),
                Flux.defer(()->{active.set(false);return Flux.just(StreamEventVO.token("must-not-leak"));})));
        var events=stream(controller(service,client,mock(com.zzp.aiagent.repository.GalleryPictureRepository.class)),identity,UUID.randomUUID().toString()).collectList().block();
        assertThat(events.getFirst().type()).isEqualTo("started");
        assertThat(events.getLast().type()).isEqualTo("error");
        assertThat(events.toString()).doesNotContain("must-not-leak","test-token");
    }
    @Test void streamEventsShareABoundedIdentityRefreshWindow() {
        var service=mock(ChatService.class);var client=mock(CoreIdentityClient.class);
        var validations=new java.util.concurrent.atomic.AtomicInteger();
        var identity=new VerifiedIdentity(10,"test-token",validations::incrementAndGet,Duration.ofSeconds(1));
        when(service.chatStream(any(),anyString())).thenReturn(Flux.range(0,2000).map(i->StreamEventVO.token("t")));
        var events=stream(controller(service,client,mock(com.zzp.aiagent.repository.GalleryPictureRepository.class)),identity,UUID.randomUUID().toString())
                .collectList().block(Duration.ofSeconds(5));
        assertThat(events).hasSize(2001);
        assertThat(validations.get()).isLessThanOrEqualTo(1);
    }
    @Test void textModerationBlocksBothNonStreamingAndStreamingBeforeModel() {
        var service=mock(ChatService.class);var safety=mock(com.zzp.aiagent.core.CoreContentSafetyClient.class);
        doThrow(new com.zzp.aiagent.exception.BusinessException(com.zzp.aiagent.exception.ErrorCode.CONTENT_REVIEW_REQUIRED))
                .when(safety).requireSafeText(anyString(),anyString(),anyString());
        var controller=controller(service,mock(com.zzp.aiagent.repository.GalleryPictureRepository.class),safety);
        String conversation=UUID.randomUUID().toString();
        var servlet=new MockHttpServletRequest();servlet.setAttribute(VerifiedIdentity.ATTRIBUTE,identity(10,new AtomicBoolean(true)));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(servlet));
        ChatRequest body=new ChatRequest("needs review",conversation,null,null,null,"chat",null,false,null,null,false);
        assertThatThrownBy(()->controller.chat(body)).isInstanceOfSatisfying(
                com.zzp.aiagent.exception.BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(40201));
        var events=controller.chatStream(body).collectList().block(Duration.ofSeconds(5));
        assertThat(events.getFirst().type()).isEqualTo("started");
        assertThat(events.getLast().type()).isEqualTo("error");
        assertThat(events.getLast().content()).isEqualTo("内容需要进一步审核");
        verifyNoInteractions(service);
        verify(safety,times(2)).requireSafeText(eq("needs review"),anyString(),startsWith("ai-text:"));
    }
}
