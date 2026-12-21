package io.dataanaagent.spi.storage;

/**
 * Canonical 8-state durable execution lifecycle for an analysis run.
 */
public enum RunState {
    QUEUED,
    RUNNING,
    WAITING_TOOL,
    WAITING_USER,
    COMPLETED,
    PARTIAL,
    FAILED,
    CANCELLED;

    public boolean isTerminal() {
        return this == COMPLETED || this == PARTIAL || this == FAILED || this == CANCELLED;
    }
}
