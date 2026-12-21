package io.dataanaagent.spi.storage;

import java.time.Instant;

/**
 * Durable record for a single tool execution step inside a run.
 */
public record StepRecord(
        String runId,
        int stepNo,
        String toolName,
        String argsHash,
        boolean readOnly,
        boolean async,
        StepState state,
        String remoteTicketId,
        String evidenceJson,
        String errorCode,
        Instant createdAt,
        Instant updatedAt
) {
}
