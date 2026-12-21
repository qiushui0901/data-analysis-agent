package io.dataanaagent.spi.event;

import java.util.List;

/**
 * Publishes durably committed events to active subscribers.
 */
public interface EventPublisher {
    void publish(String runId, List<EventEnvelope> committedEvents);
}
