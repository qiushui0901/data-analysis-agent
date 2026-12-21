package io.dataanaagent.spi.event;

/**
 * Consumer sink receiving real-time and replayed run events.
 */
public interface EventSubscriber {
    void onEvent(EventEnvelope envelope);
    default void onHeartbeat(long timestampMs) {}
    default void onComplete() {}
    default void onError(Throwable error) {}
}
