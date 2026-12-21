package io.dataanaagent.core.model;

import io.dataanaagent.spi.storage.ModelCallAuditRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded, backpressure-safe model usage monitor with incremental aggregation.
 * Fixes unbounded async queue and full-table raw scans by using:
 * 1) a bounded {@link ArrayBlockingQueue} for async persistence with explicit drop telemetry;
 * 2) incremental in-memory aggregation buckets (by day, model, task) so dashboard summaries are O(buckets), not O(rows).
 */
public final class UsageMonitor implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(UsageMonitor.class);

    public interface PersistenceSink {
        void write(ModelCallAuditRecord record);
    }

    public record AggregateBucket(
            long calls,
            long errors,
            long totalLatencyMs,
            long inputTokens,
            long outputTokens,
            long cachedTokens,
            BigDecimal totalCostUsd
    ) {
        public static AggregateBucket empty() {
            return new AggregateBucket(0, 0, 0, 0, 0, 0, BigDecimal.ZERO);
        }

        public AggregateBucket add(ModelCallAuditRecord rec) {
            return new AggregateBucket(
                    calls + 1,
                    errors + (rec.errorCategory() != null ? 1 : 0),
                    totalLatencyMs + Math.max(0L, rec.elapsedMs()),
                    inputTokens + (rec.inputTokens() == null ? 0L : rec.inputTokens()),
                    outputTokens + (rec.outputTokens() == null ? 0L : rec.outputTokens()),
                    cachedTokens + (rec.cachedTokens() == null ? 0L : rec.cachedTokens()),
                    totalCostUsd.add(rec.estimatedCostUsd() == null ? BigDecimal.ZERO : rec.estimatedCostUsd())
            );
        }
    }

    public record UsageSummary(
            AggregateBucket total,
            Map<String, AggregateBucket> byModel,
            Map<String, AggregateBucket> byTaskType,
            Map<LocalDate, AggregateBucket> dailyTrend,
            long droppedAsyncWrites
    ) {}

    private final int maxRecentRecords;
    private final ZoneId zoneId;
    private final PersistenceSink sink;
    private final ExecutorService asyncWriter;
    private final Deque<ModelCallAuditRecord> recentBuffer = new ArrayDeque<>();
    private final Map<String, AggregateBucket> byModel = new ConcurrentHashMap<>();
    private final Map<String, AggregateBucket> byTask = new ConcurrentHashMap<>();
    private final Map<LocalDate, AggregateBucket> byDay = new ConcurrentHashMap<>();
    private final AtomicLong droppedAsyncWrites = new AtomicLong(0L);
    private volatile AggregateBucket total = AggregateBucket.empty();

    public UsageMonitor(int maxRecentRecords, int asyncQueueCapacity, ZoneId zoneId, PersistenceSink sink) {
        this.maxRecentRecords = Math.max(10, maxRecentRecords);
        this.zoneId = zoneId == null ? ZoneId.of("UTC") : zoneId;
        this.sink = sink;
        if (sink != null) {
            int cap = Math.max(1, asyncQueueCapacity);
            this.asyncWriter = new ThreadPoolExecutor(
                    1, 1, 30L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(cap),
                    r -> {
                        Thread t = new Thread(r, "data-agent-usage-writer");
                        t.setDaemon(true);
                        return t;
                    },
                    new ThreadPoolExecutor.AbortPolicy()
            );
        } else {
            this.asyncWriter = null;
        }
    }

    public UsageMonitor() {
        this(500, 1024, ZoneId.of("UTC"), null);
    }

    public void record(ModelCallAuditRecord record) {
        if (record == null) return;
        synchronized (recentBuffer) {
            if (recentBuffer.size() >= maxRecentRecords) {
                recentBuffer.removeFirst();
            }
            recentBuffer.addLast(record);
            total = total.add(record);
        }
        String modelKey = record.resolvedModel() == null ? "unknown" : record.resolvedModel();
        String taskKey = record.taskType() == null ? "UNKNOWN" : record.taskType();
        LocalDate day = (record.createdAt() == null ? java.time.Instant.now() : record.createdAt())
                .atZone(zoneId).toLocalDate();

        byModel.compute(modelKey, (k, v) -> (v == null ? AggregateBucket.empty() : v).add(record));
        byTask.compute(taskKey, (k, v) -> (v == null ? AggregateBucket.empty() : v).add(record));
        byDay.compute(day, (k, v) -> (v == null ? AggregateBucket.empty() : v).add(record));

        if (asyncWriter != null && sink != null) {
            try {
                asyncWriter.execute(() -> {
                    try {
                        sink.write(record);
                    } catch (Exception ex) {
                        log.warn("Async usage persistence failed: {}", ex.getMessage());
                    }
                });
            } catch (RejectedExecutionException full) {
                droppedAsyncWrites.incrementAndGet();
            }
        }
    }

    public UsageSummary summary() {
        return new UsageSummary(
                total,
                new LinkedHashMap<>(byModel),
                new LinkedHashMap<>(byTask),
                new TreeMap<>(byDay),
                droppedAsyncWrites.get()
        );
    }

    public long droppedAsyncWrites() {
        return droppedAsyncWrites.get();
    }

    @Override
    public void close() {
        if (asyncWriter != null) {
            asyncWriter.shutdown();
        }
    }
}
