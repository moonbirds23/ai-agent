package com.zzp.aiagent.usage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.conversation.ConversationStore;
import com.zzp.aiagent.security.UserExecutionContext;
import com.zzp.aiagent.security.VerifiedIdentity;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.util.EnumMap;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="RUN_STAGE_G2_DB_TESTS", matches="true")
class UsageReservationIntegrationTest {
    private JdbcTemplate jdbc;
    private ConversationStore conversations;
    private UsageReservationService reservations;
    private UsageTurnTransaction turns;
    private UsageProperties properties;
    private DriverManagerDataSource ds;
    private long userId;

    @BeforeEach void setup() {
        assertThat(System.getenv("DB_URL")).matches("jdbc:postgresql://(127\\.0\\.0\\.1|localhost):[0-9]+/picture_stage_g2[a-z0-9_]*");
        ds = new DriverManagerDataSource(System.getenv("DB_URL"), System.getenv("DB_USERNAME"), System.getenv("DB_PASSWORD"));
        JdbcTemplate bootstrap = new JdbcTemplate(ds);
        if (!Boolean.TRUE.equals(bootstrap.queryForObject("SELECT EXISTS(SELECT 1 FROM pg_extension WHERE extname='vector')", Boolean.class)))
            bootstrap.execute("CREATE EXTENSION vector WITH SCHEMA public");
        org.flywaydb.core.Flyway.configure().dataSource(ds).schemas("ai").defaultSchema("ai")
                .table("ai_flyway_schema_history").locations("classpath:db/ai").load().migrate();
        jdbc = new JdbcTemplate(ds);
        properties = configured(10);
        conversations = proxy(new ConversationStore(jdbc, new ObjectMapper().findAndRegisterModules()));
        reservations = proxy(new UsageReservationService(jdbc, properties));
        turns = proxy(new UsageTurnTransaction(conversations, reservations));
        userId = 900_000 + Math.abs(UUID.randomUUID().getLeastSignificantBits() % 10_000_000);
        UserExecutionContext.set(new VerifiedIdentity(userId, "test", () -> {}));
    }
    @AfterEach void cleanup() { UserExecutionContext.clear(); }

    @Test void sameKeyCreatesOneReservationAndTerminalOperationIsIdempotent() {
        var accepted = turns.begin(null, "same-key-" + userId, "a".repeat(64), UsageAction.TEXT_CHAT);
        reservations.markAccepted(accepted.reservation());
        reservations.markSucceeded(accepted.reservation());
        reservations.settle(accepted.reservation(), 1L, 10L, null, false);
        reservations.settle(accepted.reservation(), 1L, 10L, null, false);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai.usage_reservation WHERE user_id=?", Long.class, userId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai.usage_ledger WHERE reservation_id=? AND entry_type='SETTLE'", Long.class, accepted.reservation().id())).isEqualTo(1);
        assertThat(reservations.release(accepted.reservation(), "LATE_RELEASE").status()).isEqualTo("SETTLED");
    }

    @Test void settleAndReleaseRaceHasOneTerminalState() throws Exception {
        var accepted = turns.begin(null, "race-" + userId, "b".repeat(64), UsageAction.TEXT_CHAT);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<?> settle = pool.submit(() -> withIdentity(() -> { await(start); reservations.settle(accepted.reservation(), 1L, 10L, null, true); }));
            Future<?> release = pool.submit(() -> withIdentity(() -> { await(start); reservations.release(accepted.reservation(), "NOT_SENT"); }));
            start.countDown(); settle.get(10, TimeUnit.SECONDS); release.get(10, TimeUnit.SECONDS);
        }
        String status = jdbc.queryForObject("SELECT status FROM ai.usage_reservation WHERE id=?", String.class, accepted.reservation().id());
        assertThat(status).isIn("SETTLED", "RELEASED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai.usage_ledger WHERE reservation_id=? AND entry_type IN ('SETTLE','RELEASE')", Long.class, accepted.reservation().id())).isEqualTo(1);
    }

    @Test void concurrentQuotaCannotOversellAndUnknownNeverReleases() throws Exception {
        properties.getActions().get(UsageAction.TEXT_CHAT).setDailyQuota(1);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var tasks = java.util.stream.IntStream.range(0,2).mapToObj(i -> pool.submit(() -> {
                try { return withIdentityResult(() -> { await(start); turns.begin(null,"quota-"+userId+"-"+i,("c"+i).repeat(32),UsageAction.TEXT_CHAT); return 1; }); }
                catch (RuntimeException limited) { return 0; }
            })).toList();
            start.countDown();
            assertThat(tasks.get(0).get(10,TimeUnit.SECONDS)+tasks.get(1).get(10,TimeUnit.SECONDS)).isEqualTo(1);
        }
        long reservationId = jdbc.queryForObject("SELECT id FROM ai.usage_reservation WHERE user_id=? ORDER BY id DESC LIMIT 1", Long.class, userId);
        var row = jdbc.queryForMap("SELECT * FROM ai.usage_reservation WHERE id=?", reservationId);
        var reservation = new UsageReservation(reservationId,userId,(UUID)row.get("conversation_id"),(UUID)row.get("turn_id"),
                (String)row.get("request_key"),UsageAction.TEXT_CHAT,1,10,"zhipu","glm-4-flash","NOT_SENT","RESERVED",true);
        reservations.markAccepted(reservation); reservations.markUnknown(reservation,"TIMEOUT"); reservations.release(reservation,"MUST_NOT_REFUND");
        assertThat(jdbc.queryForObject("SELECT status FROM ai.usage_reservation WHERE id=?",String.class,reservationId)).isEqualTo("EXPIRED_REVIEW");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai.usage_ledger WHERE reservation_id=? AND entry_type='RELEASE'",Long.class,reservationId)).isZero();
    }

    @Test void databaseRejectsIllegalStateNegativeReservationAndLedgerMutation() {
        var accepted=turns.begin(null,"constraints-"+userId,"d".repeat(64),UsageAction.TEXT_CHAT);
        assertThatThrownBy(()->jdbc.update("UPDATE ai.usage_reservation SET status='INVALID' WHERE id=?",accepted.reservation().id()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE ai.usage_reservation SET reserved_units=-1 WHERE id=?",accepted.reservation().id()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE ai.usage_ledger SET reason_code='tampered' WHERE reservation_id=?",accepted.reservation().id()))
                .isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("append-only");
        assertThatThrownBy(()->jdbc.update("DELETE FROM ai.usage_ledger WHERE reservation_id=?",accepted.reservation().id()))
                .isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("append-only");
    }

    private UsageProperties configured(long quota) {
        UsageProperties p = new UsageProperties(); p.setAllowlistOnly(false); p.setDailyPlatformBudgetMicros(1_000_000);
        var policy = new UsageProperties.Policy(); policy.setDailyQuota(quota); policy.setReservedUnits(1); policy.setReservedCostMicros(10); policy.setModel("glm-4-flash");
        var actions = new EnumMap<UsageAction, UsageProperties.Policy>(UsageAction.class); actions.put(UsageAction.TEXT_CHAT, policy); p.setActions(actions); return p;
    }
    @SuppressWarnings("unchecked") private <T>T proxy(T bean) {
        var factory=new ProxyFactory(bean);factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(ds),new AnnotationTransactionAttributeSource()));
        return (T)factory.getProxy();
    }
    private void withIdentity(Runnable work) { try(var ignored=UserExecutionContext.open(new VerifiedIdentity(userId,"test",()->{}))){work.run();} }
    private <T>T withIdentityResult(java.util.concurrent.Callable<T> work) { try(var ignored=UserExecutionContext.open(new VerifiedIdentity(userId,"test",()->{}))){return work.call();}catch(RuntimeException e){throw e;}catch(Exception e){throw new RuntimeException(e);} }
    private static void await(CountDownLatch latch) { try{latch.await();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new RuntimeException(e);} }
}
