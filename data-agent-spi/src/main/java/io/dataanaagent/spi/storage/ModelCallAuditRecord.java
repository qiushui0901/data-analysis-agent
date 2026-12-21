package io.dataanaagent.spi.storage;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Audit record for every physical model invocation attempt.
 */
public record ModelCallAuditRecord(
        String runId,
        int decisionNo,
        int callNo,
        int attempt,
        String taskType,
        String policyVersion,
        String promptVersion,
        String inputHash,
        String modelAlias,
        String resolvedModel,
        String effort,
        String fallbackReason,
        long elapsedMs,
        Long inputTokens,
        Long outputTokens,
        Long cachedTokens,
        BigDecimal estimatedCostUsd,
        String costStatus,
        String errorCategory,
        Instant createdAt
) {
}
