package io.dataanaagent.plugins.tool.sql;

import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.tool.AgentTool;
import io.dataanaagent.spi.tool.ExecutionContext;
import io.dataanaagent.spi.tool.ToolDefinition;
import io.dataanaagent.spi.tool.ToolRequest;
import io.dataanaagent.spi.tool.ToolResult;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * True background asynchronous read-only SQL tool wrapper.
 * {@link #execute} submits the delegated query immediately onto a bounded background
 * {@link ExecutorService} ({@link CompletableFuture}) so callers can overlap synchronous
 * tools concurrently while the remote/async job runs. {@link #poll} is strictly non-blocking,
 * inspecting completion state, and {@link #cancel} actively cancels the in-flight future.
 */
public final class AsyncSqlTool implements AgentTool, AutoCloseable {

    private record BackgroundJob(
            String ticketId,
            String purpose,
            CompletableFuture<ToolResult> future,
            CancellationToken jobCancelToken,
            AtomicBoolean cancelled
    ) {}

    private final String toolName;
    private final AgentTool delegate;
    private final long suggestedPollMs;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final Map<String, BackgroundJob> jobs = new ConcurrentHashMap<>();

    public AsyncSqlTool(String toolName, AgentTool delegate, int maxConcurrentJobs, long suggestedPollMs) {
        this(toolName, delegate, suggestedPollMs, createDefaultExecutor(maxConcurrentJobs), true);
    }

    public AsyncSqlTool(String toolName,
                        AgentTool delegate,
                        long suggestedPollMs,
                        ExecutorService executor,
                        boolean ownsExecutor) {
        this.toolName = toolName == null ? "sql.async" : toolName;
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.suggestedPollMs = Math.max(50L, suggestedPollMs);
        this.executor = Objects.requireNonNull(executor, "executor");
        this.ownsExecutor = ownsExecutor;
    }

    private static ExecutorService createDefaultExecutor(int threads) {
        int poolSize = Math.max(2, Math.min(threads <= 0 ? 4 : threads, 32));
        AtomicInteger seq = new AtomicInteger(1);
        return Executors.newFixedThreadPool(poolSize, r -> {
            Thread t = new Thread(r, "data-agent-async-sql-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(
                toolName,
                "Submit a read-only analytical query for background asynchronous execution and poll until completion.",
                Map.of("sql", "string (required)", "purpose", "string (optional)"),
                Map.of("columns", "string[]", "rows", "any[][]"),
                true,
                true,
                List.of("tool:" + toolName)
        );
    }

    @Override
    public ToolResult execute(ExecutionContext context, ToolRequest request) {
        context.cancellationToken().throwIfCancelled();
        String ticketId = "ticket_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        CancellationToken jobCancel = new CancellationToken();
        AtomicBoolean cancelledFlag = new AtomicBoolean(false);

        ExecutionContext bgContext = new ExecutionContext(
                context.runId(), context.tenantId(), context.ownerId(), context.sessionId(),
                context.domainId(), context.domainContext(), jobCancel, context.budgetSnapshot(), context.attributes());

        CompletableFuture<ToolResult> future = CompletableFuture.supplyAsync(() -> {
            if (cancelledFlag.get() || jobCancel.isCancelled()) {
                return ToolResult.failed("REMOTE_CANCELLED", "Async query was cancelled");
            }
            try {
                return delegate.execute(bgContext, request);
            } catch (CancellationToken.CancelledException ce) {
                return ToolResult.failed("REMOTE_CANCELLED", ce.getMessage());
            } catch (Exception ex) {
                return ToolResult.failed("ASYNC_EXECUTION_ERROR", ex.getMessage());
            }
        }, executor);

        jobs.put(ticketId, new BackgroundJob(ticketId, request.purpose(), future, jobCancel, cancelledFlag));
        return ToolResult.pending(request.purpose(), ticketId, suggestedPollMs, Map.of("tool", toolName));
    }

    @Override
    public ToolResult poll(ExecutionContext context, String remoteTicketId) {
        BackgroundJob job = jobs.get(remoteTicketId);
        if (job == null) {
            return ToolResult.failed("TICKET_NOT_FOUND", "Unknown remote ticket: " + remoteTicketId);
        }
        if (job.cancelled().get()) {
            jobs.remove(remoteTicketId);
            return ToolResult.failed("REMOTE_CANCELLED", "Remote ticket was cancelled");
        }
        if (!job.future().isDone()) {
            return ToolResult.pending(job.purpose(), remoteTicketId, suggestedPollMs, Map.of("state", "RUNNING"));
        }
        jobs.remove(remoteTicketId);
        try {
            return job.future().getNow(ToolResult.failed("ASYNC_MISSING_RESULT", "No result produced"));
        } catch (CancellationException ce) {
            return ToolResult.failed("REMOTE_CANCELLED", "Remote ticket was cancelled");
        } catch (Exception ex) {
            return ToolResult.failed("ASYNC_EXECUTION_ERROR", ex.getMessage());
        }
    }

    @Override
    public boolean cancel(ExecutionContext context, String remoteTicketId) {
        BackgroundJob job = jobs.remove(remoteTicketId);
        if (job == null) return true;
        job.cancelled().set(true);
        job.jobCancelToken().cancel("REMOTE_CANCELLED");
        job.future().cancel(true);
        return true;
    }

    public int activeJobCount() {
        return jobs.size();
    }

    @Override
    public void close() {
        for (BackgroundJob job : jobs.values()) {
            job.cancelled().set(true);
            job.jobCancelToken().cancel("SHUTDOWN");
            job.future().cancel(true);
        }
        jobs.clear();
        if (ownsExecutor) {
            executor.shutdownNow();
        }
    }
}
