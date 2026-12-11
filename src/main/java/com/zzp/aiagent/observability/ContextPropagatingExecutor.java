package com.zzp.aiagent.observability;

import com.zzp.aiagent.conversation.TurnExecutionContext;
import com.zzp.aiagent.security.UserExecutionContext;
import com.zzp.aiagent.security.VerifiedIdentity;
import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * Virtual-thread async runner that explicitly captures and restores:
 * <ul>
 *   <li>Micrometer / OpenTelemetry observation &amp; tracing ThreadLocals</li>
 *   <li>{@link UserExecutionContext} authenticated identity</li>
 *   <li>{@link TurnExecutionContext} turn-scoped state</li>
 * </ul>
 * Replaces bare {@code CompletableFuture.supplyAsync(..., ForkJoinPool.commonPool())}
 * so async LLM/RAG/Memory preparation never loses trace spans or user identity.
 */
public final class ContextPropagatingExecutor {

    private static final ExecutorService VIRTUAL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final ContextSnapshotFactory SNAPSHOT_FACTORY = ContextSnapshotFactory.builder().build();

    private ContextPropagatingExecutor() {
    }

    public static <T> CompletableFuture<T> supplyAsync(Supplier<T> supplier) {
        ContextSnapshot snapshot = SNAPSHOT_FACTORY.captureAll();
        VerifiedIdentity identity = UserExecutionContext.get();
        TurnExecutionContext turn = TurnExecutionContext.get();
        return CompletableFuture.supplyAsync(() -> {
            try (ContextSnapshot.Scope ignoredObs = snapshot.setThreadLocals();
                 UserExecutionContext.Scope ignoredUser = UserExecutionContext.open(identity);
                 TurnExecutionContext.Scope ignoredTurn = TurnExecutionContext.open(turn)) {
                return supplier.get();
            }
        }, VIRTUAL_EXECUTOR);
    }
}
