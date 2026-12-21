package io.dataanaagent.spi.scheduler;

/**
 * Pluggable scheduler abstraction for triggering run advancement and periodic polling.
 */
public interface SchedulerProvider extends AutoCloseable {
    void trigger(String runId);
    void start();
    @Override
    void close();
}
