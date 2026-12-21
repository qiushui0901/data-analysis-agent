package io.dataanaagent.runtime.coordinator;

import io.dataanaagent.spi.scheduler.SchedulerProvider;
import io.dataanaagent.spi.storage.RunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * Multi-threaded lease-aware run scheduler.
 * Fixes single-thread scheduler starvation by using a configurable multi-threaded worker pool
 * (defaulting to at least 2 threads) and a separate polling thread, with lock-free in-flight
 * deduplication and double-checked {@code pendingRetrigger} so wakeups are never lost.
 */
public final class RunScheduler implements SchedulerProvider {
    private static final Logger log = LoggerFactory.getLogger(RunScheduler.class);

    private final RunRepository repository;
    private final BiConsumer<String, String> advanceHandler;
    private final String instanceId;
    private final int workerThreads;
    private final long pollIntervalMs;
    private final Clock clock;
    private final ExecutorService workerPool;
    private final ScheduledExecutorService poller;
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingRetrigger = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean started = new AtomicBoolean(false);

    public RunScheduler(RunRepository repository,
                        BiConsumer<String, String> advanceHandler,
                        String instanceId,
                        int workerThreads,
                        long pollIntervalMs,
                        Clock clock) {
        this.repository = repository;
        this.advanceHandler = advanceHandler;
        this.instanceId = (instanceId == null || instanceId.isBlank())
                ? "worker-" + UUID.randomUUID().toString().substring(0, 8) : instanceId;
        this.workerThreads = Math.max(2, Math.min(workerThreads, 32));
        this.pollIntervalMs = Math.max(50L, pollIntervalMs);
        this.clock = clock == null ? Clock.systemUTC() : clock;

        AtomicInteger seq = new AtomicInteger(1);
        this.workerPool = new ThreadPoolExecutor(
                this.workerThreads,
                this.workerThreads,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(512),
                r -> {
                    Thread t = new Thread(r, "data-agent-worker-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
        this.poller = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "data-agent-poller");
            t.setDaemon(true);
            return t;
        });
    }

    public RunScheduler(RunRepository repository, BiConsumer<String, String> advanceHandler) {
        this(repository, advanceHandler, null, Math.max(2, Runtime.getRuntime().availableProcessors()), 250L, Clock.systemUTC());
    }

    public String instanceId() {
        return instanceId;
    }

    public int workerThreads() {
        return workerThreads;
    }

    @Override
    public void start() {
        if (started.compareAndSet(false, true)) {
            poller.scheduleWithFixedDelay(this::pollOnce, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
        }
    }

    public void pollOnce() {
        try {
            List<String> due = repository.findDueOrExpiredRuns(clock.instant(), workerThreads * 2);
            for (String runId : due) {
                trigger(runId);
            }
        } catch (Exception ex) {
            log.warn("RunScheduler poll failed: {}", ex.getMessage());
        }
    }

    @Override
    public void trigger(String runId) {
        if (workerPool.isShutdown() || runId == null || runId.isBlank()) return;
        if (!inFlight.add(runId)) {
            pendingRetrigger.add(runId);
            // Double-check to avoid lost wakeup between worker removal and pendingRetrigger.add
            if (inFlight.add(runId)) {
                pendingRetrigger.remove(runId);
                submit(runId);
            }
            return;
        }
        submit(runId);
    }

    private void submit(String runId) {
        try {
            workerPool.execute(() -> {
                try {
                    advanceHandler.accept(runId, instanceId);
                } catch (Exception ex) {
                    log.warn("Worker step failed runId={} instance={}", runId, instanceId, ex);
                } finally {
                    inFlight.remove(runId);
                    if (pendingRetrigger.remove(runId)) {
                        trigger(runId);
                    }
                }
            });
        } catch (RejectedExecutionException full) {
            inFlight.remove(runId);
            pendingRetrigger.remove(runId);
            log.warn("Worker pool queue full for runId={}, will retry on next poll", runId);
        }
    }

    @Override
    public void close() {
        poller.shutdownNow();
        workerPool.shutdown();
        try {
            if (!workerPool.awaitTermination(10, TimeUnit.SECONDS)) workerPool.shutdownNow();
        } catch (InterruptedException interrupted) {
            workerPool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
