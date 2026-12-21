package io.dataanaagent.spi.event;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Monotonically sequenced event envelope delivered to subscribers.
 */
public record EventEnvelope(
        String runId,
        long seq,
        String eventType,
        Map<String, Object> payload,
        Instant createdAt
) {
    public EventEnvelope {
        payload = payload == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(payload));
    }
}
