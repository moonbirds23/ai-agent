package com.zzp.aiagent.usage;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-local marker for one paid execution that does not belong to an accepted chat turn
 * (standalone semantic search, standalone picture analysis, reindex).
 *
 * <p>The owner ({@link UsageStandaloneActionService}) reserves exactly one action for the whole
 * request and keeps the reservation open while {@code work} runs. Every paid provider/embedding
 * call executed under this scope must belong to {@link #action()}; a call for any other action is
 * refused before it is issued (fail-closed) because nothing paid for it.
 *
 * <p>{@link #markProviderCallAttempted()} is set by {@link UsageSecondaryActionService} immediately
 * before a covered call is handed to the provider. It lets the owner distinguish "the covered
 * provider/embedding call was really issued" (settle) from "the flow never reached the provider"
 * (release, never charge).
 */
public final class UsageStandaloneScope implements AutoCloseable {
    private static final ThreadLocal<UsageStandaloneScope> CURRENT = new ThreadLocal<>();

    private final UsageAction action;
    private final UsageStandaloneScope previous;
    private final AtomicBoolean providerCallAttempted = new AtomicBoolean();

    private UsageStandaloneScope(UsageAction action, UsageStandaloneScope previous) {
        this.action = action;
        this.previous = previous;
    }

    public static UsageStandaloneScope open(UsageAction action) {
        UsageStandaloneScope scope = new UsageStandaloneScope(action, CURRENT.get());
        CURRENT.set(scope);
        return scope;
    }

    /** @return the scope installed for the current request/thread, or {@code null}. */
    public static UsageStandaloneScope current() {
        return CURRENT.get();
    }

    public UsageAction action() {
        return action;
    }

    public boolean covers(UsageAction candidate) {
        return action == candidate;
    }

    public void markProviderCallAttempted() {
        providerCallAttempted.set(true);
    }

    public boolean providerCallAttempted() {
        return providerCallAttempted.get();
    }

    @Override
    public void close() {
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
    }
}
