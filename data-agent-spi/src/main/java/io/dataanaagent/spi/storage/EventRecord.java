package io.dataanaagent.spi.storage;

import java.time.Instant;

/**
 * Sequenced durable event record for SSE / stream replay.
 */
public record EventRecord(
        String runId,
        long seq,
        String eventType,
        String payloadJson,
        Instant createdAt
) {
}
