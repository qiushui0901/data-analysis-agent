package io.dataanaagent.core.model;

import io.dataanaagent.spi.control.BudgetLimits;
import io.dataanaagent.spi.control.BudgetSnapshot;
import io.dataanaagent.spi.model.ModelUsage;

import java.math.BigDecimal;
import java.util.concurrent.TimeUnit;

/**
 * Thread-safe, atomic budget ledger shared across all model calls in a run.
 * Supports snapshotting and restoration across pauses and restarts without resetting consumed limits.
 */
public final class BudgetLedger {
    private final long deadlineNanos;
    private int callsLeft;
    private long tokensLeft;
    private BigDecimal knownCostUsd;
    private int unpricedAttempts;
    private final BigDecimal maxCostUsd;

    public BudgetLedger(BudgetLimits limits) {
        this(limits.maxModelCalls(), limits.maxTokens(), limits.timeoutMs(), limits.maxCostUsd());
    }

    public BudgetLedger(int maxCalls, long maxTokens, long timeoutMs) {
        this(maxCalls, maxTokens, timeoutMs, null);
    }

    public BudgetLedger(int maxCalls, long maxTokens, long timeoutMs, BigDecimal maxCostUsd) {
        if (maxCalls <= 0 || maxTokens <= 0 || timeoutMs <= 0) {
            throw new IllegalArgumentException("Budget limits must be positive");
        }
        this.callsLeft = maxCalls;
        this.tokensLeft = maxTokens;
        this.deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        this.knownCostUsd = BigDecimal.ZERO;
        this.unpricedAttempts = 0;
        this.maxCostUsd = maxCostUsd;
    }

    private BudgetLedger(int callsLeft, long tokensLeft, long remainingMs,
                         BigDecimal knownCostUsd, int unpricedAttempts, BigDecimal maxCostUsd) {
        this.callsLeft = Math.max(0, callsLeft);
        this.tokensLeft = Math.max(0L, tokensLeft);
        this.deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, remainingMs));
        this.knownCostUsd = knownCostUsd == null ? BigDecimal.ZERO : knownCostUsd;
        this.unpricedAttempts = Math.max(0, unpricedAttempts);
        this.maxCostUsd = maxCostUsd;
    }

    public static BudgetLedger restore(BudgetSnapshot snapshot) {
        return restore(snapshot, null);
    }

    public static BudgetLedger restore(BudgetSnapshot snapshot, BigDecimal maxCostUsd) {
        return new BudgetLedger(
                snapshot.callsLeft(),
                snapshot.tokensLeft(),
                snapshot.remainingMs(),
                snapshot.knownCostUsd(),
                snapshot.unpricedAttempts(),
                maxCostUsd
        );
    }

    public synchronized int reserve(long estimatedTokens, int modelTimeoutMs) {
        long remMs = remainingMs();
        if (callsLeft <= 0 || estimatedTokens > tokensLeft || remMs <= 0) {
            throw new IllegalStateException("MODEL_BUDGET_EXHAUSTED");
        }
        if (maxCostUsd != null && knownCostUsd.compareTo(maxCostUsd) >= 0) {
            throw new IllegalStateException("MODEL_COST_BUDGET_EXHAUSTED");
        }
        callsLeft--;
        tokensLeft -= estimatedTokens;
        return (int) Math.min(remMs, Math.max(1000L, modelTimeoutMs));
    }

    public synchronized void settle(long estimatedTokens, ModelUsage actualUsage, BigDecimal actualCostUsd) {
        settle(estimatedTokens, true, actualUsage, actualCostUsd);
    }

    /**
     * Settles a reserved call:
     * - If the call FAILED ({@code callSucceeded == false}) and returned no usage, refunds the conservative
     *   token reservation so failed attempts do not starve subsequent retries (the physical call count remains spent).
     * - If the call SUCCEEDED with explicit usage, adjusts {@code tokensLeft} to exact usage.
     * - If the call SUCCEEDED without usage telemetry, retains the conservative reservation.
     */
    public synchronized void settle(long estimatedTokens,
                                    boolean callSucceeded,
                                    ModelUsage actualUsage,
                                    BigDecimal actualCostUsd) {
        if (actualUsage != null && actualUsage.inputTokens() != null && actualUsage.outputTokens() != null) {
            long actualTotal = actualUsage.inputTokens() + actualUsage.outputTokens();
            tokensLeft = Math.max(0L, tokensLeft + estimatedTokens - actualTotal);
        } else if (!callSucceeded) {
            tokensLeft += Math.max(0L, estimatedTokens);
        }
        if (actualCostUsd == null) {
            unpricedAttempts++;
        } else {
            knownCostUsd = knownCostUsd.add(actualCostUsd);
        }
    }

    public synchronized boolean expired() {
        return deadlineNanos - System.nanoTime() <= 0;
    }

    public synchronized long remainingMs() {
        long nanos = deadlineNanos - System.nanoTime();
        return nanos <= 0 ? 0L : TimeUnit.NANOSECONDS.toMillis(nanos);
    }

    public synchronized int callsLeft() {
        return callsLeft;
    }

    public synchronized long tokensLeft() {
        return tokensLeft;
    }

    public synchronized BigDecimal knownCostUsd() {
        return knownCostUsd;
    }

    public synchronized int unpricedAttempts() {
        return unpricedAttempts;
    }

    public synchronized BudgetSnapshot snapshot() {
        return new BudgetSnapshot(callsLeft, tokensLeft, remainingMs(), knownCostUsd, unpricedAttempts);
    }
}
