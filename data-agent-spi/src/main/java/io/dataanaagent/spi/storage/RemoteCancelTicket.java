package io.dataanaagent.spi.storage;

import java.time.Instant;

/**
 * Durable record of a remote async query cancellation request that must be retried until confirmed.
 */
public record RemoteCancelTicket(
        String ticketId,
        String runId,
        int stepNo,
        String toolName,
        String remoteTicketId,
        String status,
        int attempts,
        Instant createdAt,
        Instant updatedAt
) {
}
