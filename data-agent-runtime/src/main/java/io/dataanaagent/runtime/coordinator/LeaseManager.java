package io.dataanaagent.runtime.coordinator;

import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.storage.RunRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Manages optimistic lease acquisition timestamps and periodic background lease renewal
 * during long-running planning or tool execution steps.
 */
public final class LeaseManager implements AutoCloseable {

    private final RunRepository repository;
    private final Duration leaseDuration;
    private final Clock clock;
    private final ScheduledExecutorService renewer;

    public LeaseManager(RunRepository repository, Duration leaseDuration, Clock clock) {
        this.repository = repository;
        this.leaseDuration = leaseDuration == null ? Duration.ofSeconds(30) : leaseDuration;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.renewer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "data-agent-lease-renewer");
            t.setDaemon(true);
            return t;
        });
    }

    public Instant computeLeaseUntil() {
        return clock.instant().plus(leaseDuration);
    }

    public AutoCloseable startHeartbeat(String runId, String leaseOwner, long expectedVersion, CancellationToken cancelToken) {
        long intervalMs = Math.max(500L, leaseDuration.toMillis() / 3L);
        ScheduledFuture<?> future = renewer.scheduleAtFixedRate(() -> {
            if (cancelToken != null && cancelToken.isCancelled()) {
                return;
            }
            boolean renewed = repository.renewLease(runId, leaseOwner, expectedVersion, computeLeaseUntil());
            if (!renewed && cancelToken != null) {
                cancelToken.cancel("LEASE_LOST");
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        return () -> future.cancel(false);
    }

    @Override
    public void close() {
        renewer.shutdownNow();
    }
}
