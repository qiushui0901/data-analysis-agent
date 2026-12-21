package io.dataanaagent.spi.control;

import java.math.BigDecimal;

/**
 * Serializable snapshot of remaining budget used for persistence across pauses and restarts.
 */
public record BudgetSnapshot(
        int callsLeft,
        long tokensLeft,
        long remainingMs,
        BigDecimal knownCostUsd,
        int unpricedAttempts
) {
    public BudgetSnapshot {
        knownCostUsd = knownCostUsd == null ? BigDecimal.ZERO : knownCostUsd;
    }
}
