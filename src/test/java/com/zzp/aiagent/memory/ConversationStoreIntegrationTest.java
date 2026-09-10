package com.zzp.aiagent.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.conversation.*;
import com.zzp.aiagent.model.dto.memory.ChatMessageRecord;
import com.zzp.aiagent.model.vo.ChatResponseVO;
import com.zzp.aiagent.security.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="RUN_EXTERNAL_INTEGRATION_TESTS",matches="true")
class ConversationStoreIntegrationTest {
    private JdbcTemplate jdbc;private ConversationStore store;private AiChatHistoryRepository history;
    private VerifiedIdentity identity;
    @BeforeEach void setup(){
        assertThat(System.getenv("DB_URL")).matches("jdbc:postgresql://(127\\.0\\.0\\.1|localhost):[0-9]+/picture_stage_e[a-z_]*");
        var ds=new DriverManagerDataSource(System.getenv("DB_URL"),System.getenv("DB_USERNAME"),System.getenv("DB_PASSWORD"));
        JdbcTemplate bootstrap=new JdbcTemplate(ds);
        Boolean vectorInstalled=bootstrap.queryForObject("SELECT EXISTS(SELECT 1 FROM pg_extension WHERE extname='vector')",Boolean.class);
        if(!Boolean.TRUE.equals(vectorInstalled))bootstrap.execute("CREATE EXTENSION vector WITH SCHEMA public");
        org.flywaydb.core.Flyway.configure().dataSource(ds).schemas("ai").defaultSchema("ai").table("ai_flyway_schema_history").locations("classpath:db/ai").load().migrate();
        jdbc=new JdbcTemplate(ds);var mapper=new ObjectMapper().findAndRegisterModules();
        store=proxy(new ConversationStore(jdbc,mapper),ds);
        history=proxy(new AiChatHistoryRepository(jdbc,mapper),ds);
        identity=new VerifiedIdentity(100000+Math.abs(UUID.randomUUID().getLeastSignificantBits()%100000000),"test-only",()->{});
        UserExecutionContext.set(identity);
    }
    @SuppressWarnings("unchecked") private <T>T proxy(T bean,DriverManagerDataSource ds){
        var factory=new org.springframework.aop.framework.ProxyFactory(bean);factory.setProxyTargetClass(true);
        factory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(new DataSourceTransactionManager(ds),new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        return (T)factory.getProxy();
    }
    @AfterEach void cleanup(){UserExecutionContext.clear();TurnExecutionContext.clear();}
    @Test void resultAndMessagesCommitAtomicallyAndRetryReplays(){
        var turn=store.begin(null,"request-1","a".repeat(64));var execution=turn.execution();
        try(var scope=TurnExecutionContext.open(execution)){history.saveBatch(List.of(new ChatMessageRecord(turn.key(),"USER","question"),new ChatMessageRecord(turn.key(),"ASSISTANT","answer")));}
        assertThat(history.countByConversation(turn.key())).isZero();
        var response=new ChatResponseVO(turn.conversationId().toString(),"chat","answer",null,null,turn.id().toString(),null,null);
        store.complete(turn,execution,response);
        assertThat(history.findByConversation(turn.key(),10)).extracting(ChatMessageRecord::content).containsExactly("question","answer");
        assertThat(store.begin(null,"request-1","a".repeat(64)).result()).isEqualTo(response);
        assertThatThrownBy(()->store.begin(null,"request-1","b".repeat(64))).isInstanceOf(com.zzp.aiagent.exception.BusinessException.class);
    }
    @Test void invalidMessageRollsBackResultAndWholeBatch(){
        var turn=store.begin(null,"request-2","a".repeat(64));var execution=turn.execution();
        execution.stage(List.of(new ChatMessageRecord(turn.key(),"USER","first"),new ChatMessageRecord(turn.key(),"INVALID","bad")));
        assertThatThrownBy(()->store.complete(turn,execution,ChatResponseVO.textOnly(turn.key(),"answer"))).isInstanceOf(RuntimeException.class);
        assertThat(history.countByConversation(turn.key())).isZero();
        assertThat(store.status(turn.conversationId().toString(),turn.id().toString()).status()).isEqualTo("RUNNING");
    }
    @Test void archiveAndForeignOwnerCannotCompleteOrRead(){
        var turn=store.begin(null,"request-3","a".repeat(64));
        try(var scope=UserExecutionContext.open(new VerifiedIdentity(identity.userId()+1,"other",()->{}))){
            assertThatThrownBy(()->store.resolve(turn.conversationId().toString())).isInstanceOf(com.zzp.aiagent.exception.BusinessException.class);
        }
        history.deleteByConversation(turn.key());
        assertThatThrownBy(()->store.complete(turn,turn.execution(),ChatResponseVO.textOnly(turn.key(),"late"))).isInstanceOf(com.zzp.aiagent.exception.BusinessException.class);
        assertThatThrownBy(()->history.findByConversation(turn.key(),10)).isInstanceOf(com.zzp.aiagent.exception.BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM ai.chat_turn WHERE id=?",String.class,turn.id())).isEqualTo("CANCELLED");
    }
    @Test void expiredExecutionCannotCommitAndNewTurnCanStart(){
        var turn=store.begin(null,"old","a".repeat(64));
        jdbc.update("UPDATE ai.chat_turn SET lease_until=now()-interval '1 second' WHERE id=?",turn.id());
        assertThatThrownBy(()->store.complete(turn,turn.execution(),ChatResponseVO.textOnly(turn.key(),"late"))).isInstanceOf(com.zzp.aiagent.exception.BusinessException.class);
        assertThat(store.status(turn.conversationId().toString(),turn.id().toString()).status()).isEqualTo("INTERRUPTED");
        assertThatThrownBy(()->store.begin(turn.conversationId().toString(),"old","a".repeat(64)))
                .isInstanceOf(com.zzp.aiagent.exception.BusinessException.class)
                .hasMessageContaining("新的幂等键");
        store.stop(turn,"FAILED");
        assertThat(store.begin(turn.conversationId().toString(),"new","b".repeat(64)).id()).isNotEqualTo(turn.id());
    }
    @Test void cancelledOrFailedTurnCannotBeReactivatedWithSameKey(){
        var cancelled=store.begin(null,"cancel-once","c".repeat(64));
        assertThat(store.cancel(cancelled.conversationId().toString(),cancelled.id().toString()).status()).isEqualTo("CANCELLED");
        assertThatThrownBy(()->store.begin(cancelled.conversationId().toString(),"cancel-once","c".repeat(64)))
                .isInstanceOf(com.zzp.aiagent.exception.BusinessException.class);
        var failed=store.begin(cancelled.conversationId().toString(),"fail-once","f".repeat(64));
        store.stop(failed,"FAILED");
        assertThatThrownBy(()->store.begin(cancelled.conversationId().toString(),"fail-once","f".repeat(64)))
                .isInstanceOf(com.zzp.aiagent.exception.BusinessException.class);
        assertThat(store.list(cancelled.conversationId().toString(),0,10)).extracting(ConversationStore.TurnView::requestKey)
                .containsExactly("fail-once","cancel-once");
    }
    @Test void concurrentTurnsInSameConversationAdmitExactlyOne() throws Exception {
        UUID id=store.create();var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var tasks=java.util.stream.IntStream.range(0,2).mapToObj(i->pool.submit(()->{
                try(var scope=UserExecutionContext.open(identity)){start.await();try{store.begin(id.toString(),"concurrent-"+i,"c".repeat(64));return 1;}
                    catch(com.zzp.aiagent.exception.BusinessException conflict){assertThat(conflict.getCode()).isEqualTo(40900);return 0;}}
            })).toList();start.countDown();assertThat(tasks.get(0).get(10,TimeUnit.SECONDS)+tasks.get(1).get(10,TimeUnit.SECONDS)).isEqualTo(1);
        }
    }
    @Test void importsSameLegacyUuidForTwoOwnersWithoutMixingIdsOrMedia() throws Exception {
        jdbc.execute("CREATE TABLE IF NOT EXISTS public.chat_message(id bigserial PRIMARY KEY,conversation_id varchar(255) NOT NULL,role varchar(16) NOT NULL,content text,image_refs jsonb,metadata jsonb,created_at timestamptz DEFAULT now())");
        jdbc.execute("CREATE TABLE IF NOT EXISTS public.chat_conversation_archive(conversation_id varchar(255) PRIMARY KEY)");
        String oldId=UUID.randomUUID().toString();
        Long a=jdbc.queryForObject("INSERT INTO core.app_user(user_account,password_hash,display_name,role) VALUES(?,'$2a$10$testOnlyHashValueNotUsedForLogin','migration-test','USER') RETURNING id",Long.class,"import_a_"+System.nanoTime());
        Long b=jdbc.queryForObject("INSERT INTO core.app_user(user_account,password_hash,display_name,role) VALUES(?,'$2a$10$testOnlyHashValueNotUsedForLogin','migration-test','USER') RETURNING id",Long.class,"import_b_"+System.nanoTime());
        for(long owner:List.of(a,b))jdbc.update("INSERT INTO public.chat_message(conversation_id,role,content,image_refs) VALUES(?,'USER',?, '[{\"type\":\"GALLERY\",\"pictureId\":42}]'::jsonb)","user-"+owner+":"+oldId,"owner-"+owner);
        String script=java.nio.file.Files.readString(java.nio.file.Path.of("../picture-ai-platform/scripts/import-stage-d-history.sql"));
        jdbc.execute(script);jdbc.execute(script);
        UUID mappedA,mappedB;
        try(var scope=UserExecutionContext.open(new VerifiedIdentity(a,"test",()->{}))){
            mappedA=store.resolve(oldId);
            var records=history.findByConversation(ConversationKeys.owned(a,mappedA.toString()),10);
            assertThat(records).hasSize(1);assertThat(records.getFirst().content()).isEqualTo("owner-"+a);
            assertThat(records.getFirst().imageRefs().getFirst().type()).isEqualTo("TEXT_DESCRIPTION");
        }
        try(var scope=UserExecutionContext.open(new VerifiedIdentity(b,"test",()->{}))){mappedB=store.resolve(oldId);
            assertThatThrownBy(()->store.resolve(mappedA.toString())).isInstanceOf(com.zzp.aiagent.exception.BusinessException.class);
        }
        assertThat(mappedA).isNotEqualTo(mappedB);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM public.chat_message WHERE conversation_id IN (?,?)",Long.class,"user-"+a+":"+oldId,"user-"+b+":"+oldId)).isEqualTo(2L);
    }
}
