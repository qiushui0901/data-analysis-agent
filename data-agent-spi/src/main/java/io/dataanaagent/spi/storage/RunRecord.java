package io.dataanaagent.spi.storage;

import java.time.Instant;

/**
 * Durable snapshot of an analysis run.
 */
public record RunRecord(
        String runId,
        String tenantId,
        String ownerId,
        String sessionId,
        String domainId,
        String mode,
        String policyVersion,
        String clientRequestId,
        String requestFingerprint,
        String parentRunId,
        String goal,
        String stateJson,
        String budgetJson,
        RunState state,
        long version,
        String leaseOwner,
        Instant leaseUntil,
        Instant nextRunAt,
        Instant deadline,
        boolean cancelRequested,
        String pendingQuestionId,
        String resultJson,
        Instant createdAt,
        Instant updatedAt
) {
}
