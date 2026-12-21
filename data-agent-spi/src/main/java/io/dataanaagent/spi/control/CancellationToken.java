package io.dataanaagent.spi.control;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cooperative cancellation token propagated across planning, model calls, and tool executions.
 */
public final class CancellationToken {
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile String reason;

    public static CancellationToken none() {
        return new CancellationToken();
    }

    public void cancel(String reason) {
        this.reason = reason;
        this.cancelled.set(true);
    }

    public boolean isCancelled() {
        return cancelled.get() || Thread.currentThread().isInterrupted();
    }

    public String reason() {
        return reason;
    }

    public void throwIfCancelled() {
        if (isCancelled()) {
            throw new CancelledException(reason == null ? "RUN_CANCELLED" : reason);
        }
    }

    public static final class CancelledException extends RuntimeException {
        public CancelledException(String message) {
            super(message);
        }
    }
}
