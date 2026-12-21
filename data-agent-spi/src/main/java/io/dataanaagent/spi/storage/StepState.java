package io.dataanaagent.spi.storage;

/**
 * Durable step states protecting against duplicate remote async submissions during crash recovery.
 */
public enum StepState {
    PENDING_LOCAL,
    SUBMITTING,
    PENDING_REMOTE,
    READY,
    EMPTY,
    FAILED,
    UNKNOWN,
    CANCELLED
}
