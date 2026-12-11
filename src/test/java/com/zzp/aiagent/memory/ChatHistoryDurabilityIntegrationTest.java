package com.zzp.aiagent.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.model.dto.memory.ChatMessageRecord;
import com.zzp.aiagent.repository.ChatHistoryRepository;
import com.zzp.aiagent.repository.impl.JdbcChatHistoryRepository;
import com.zzp.aiagent.security.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;

/** Real PG transactions, isolated tables; no provider, Redis or shared schema changes. */
@EnabledIfEnvironmentVariable(named="RUN_EXTERNAL_INTEGRATION_TESTS", matches="true")
class ChatHistoryDurabilityIntegrationTest {
    private JdbcTemplate jdbc;
    private ChatHistoryRepository history;
    private String key;
    private final AtomicBoolean active=new AtomicBoolean(true);
    private VerifiedIdentity identity;

    @BeforeEach void setup() {
        String schema="e_history_"+UUID.randomUUID().toString().replace("-", "");
        var admin=new DriverManagerDataSource(System.getenv("DB_URL"),System.getenv("DB_USERNAME"),System.getenv("DB_PASSWORD"));
        new JdbcTemplate(admin).execute("CREATE SCHEMA "+schema);
        String url=System.getenv("DB_URL")+(System.getenv("DB_URL").contains("?")?"&":"?")+"currentSchema="+schema;
        var source=new DriverManagerDataSource(url,System.getenv("DB_USERNAME"),System.getenv("DB_PASSWORD"));
        jdbc=new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE chat_message(id bigserial PRIMARY KEY,conversation_id varchar(100) NOT NULL,role varchar(16) NOT NULL,content text,image_refs jsonb,metadata jsonb,created_at timestamptz NOT NULL DEFAULT now())");
        jdbc.execute("CREATE TABLE chat_conversation_archive(conversation_id varchar(100) PRIMARY KEY)");
        var proxy=new org.springframework.aop.framework.ProxyFactory(new JdbcChatHistoryRepository(jdbc,new ObjectMapper()));
        proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
                new DataSourceTransactionManager(source),new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        history=(ChatHistoryRepository)proxy.getProxy();
        key="user-42:"+UUID.randomUUID();
        identity=new VerifiedIdentity(42,"test-only",()->{if(!active.get())throw new LoginFailure(401);});
        UserExecutionContext.set(identity);
    }
    @AfterEach void cleanup(){UserExecutionContext.clear();}

    @Test void batchFailureRollsBackFirstMessage() {
        assertThatThrownBy(()->history.saveBatch(List.of(new ChatMessageRecord(key,"USER","first"),
                new ChatMessageRecord(key,null,"invalid")))).isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message",Long.class)).isZero();
    }

    @Test void acceptedBatchSurvivesLaterLogoutAndRepositoryRecreation() {
        history.saveBatch(List.of(new ChatMessageRecord(key,"USER","question"),new ChatMessageRecord(key,"ASSISTANT","answer")));
        active.set(false);
        assertThatThrownBy(()->history.findByConversation(key,10)).isInstanceOf(LoginFailure.class);
        active.set(true);
        var recreated=new JdbcChatHistoryRepository(jdbc,new ObjectMapper());
        assertThat(recreated.findByConversation(key,10)).extracting(ChatMessageRecord::content).containsExactly("question","answer");
    }

    @Test void archiveRacingBatchCannotResurrectHistory() throws Exception {
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var write=pool.submit(()->{try(var scope=UserExecutionContext.open(identity)) {
                start.await();
                try {history.saveBatch(List.of(new ChatMessageRecord(key,"USER","question"),new ChatMessageRecord(key,"ASSISTANT","answer")));}
                catch(com.zzp.aiagent.exception.BusinessException archived){assertThat(archived.getCode()).isEqualTo(40400);}
                return true;
            }});
            var archive=pool.submit(()->{try(var scope=UserExecutionContext.open(identity)){start.await();history.deleteByConversation(key);return true;}});
            start.countDown();write.get(10,TimeUnit.SECONDS);archive.get(10,TimeUnit.SECONDS);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message",Long.class)).isZero();
        assertThatThrownBy(()->history.saveBatch(List.of(new ChatMessageRecord(key,"USER","late"))))
                .isInstanceOf(com.zzp.aiagent.exception.BusinessException.class);
    }
}
