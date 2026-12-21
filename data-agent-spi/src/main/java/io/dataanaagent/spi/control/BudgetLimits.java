package io.dataanaagent.spi.control;

import java.math.BigDecimal;

/**
 * Immutable budget limit specification per execution mode.
 */
public record BudgetLimits(
        int maxModelCalls,
        long maxTokens,
        long timeoutMs,
        int maxTurns,
        int maxToolExecutions,
        int maxRemoteSubmissions,
        BigDecimal maxCostUsd
) {
    public static BudgetLimits quick() {
        return new BudgetLimits(3, 16_384L, 60_000L, 2, 2, 0, null);
    }

    public static BudgetLimits standard() {
        return new BudgetLimits(14, 65_536L, 900_000L, 8, 6, 2, null);
    }

    public static BudgetLimits deep() {
        return new BudgetLimits(20, 131_072L, 1_200_000L, 10, 8, 3, null);
    }
}
