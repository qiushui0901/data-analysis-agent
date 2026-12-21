package io.dataanaagent.plugins;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import io.dataanaagent.core.sql.SqlSafetyValidator;
import io.dataanaagent.plugins.model.OpenAiCompatibleModelProvider;
import io.dataanaagent.plugins.storage.jdbc.JdbcRunRepository;
import io.dataanaagent.plugins.storage.memory.InMemoryRunRepository;
import io.dataanaagent.plugins.tool.mcp.McpClient;
import io.dataanaagent.plugins.tool.mcp.McpToolAdapter;
import io.dataanaagent.plugins.tool.sql.AsyncSqlTool;
import io.dataanaagent.plugins.tool.sql.JdbcReadOnlySqlTool;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.domain.DatasetDefinition;
import io.dataanaagent.spi.domain.DomainContext;
import io.dataanaagent.spi.model.DataClass;
import io.dataanaagent.spi.model.ModelException;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelTaskType;
import io.dataanaagent.spi.storage.ModelCallAuditRecord;
import io.dataanaagent.spi.storage.RunRecord;
import io.dataanaagent.spi.storage.RunRepository;
import io.dataanaagent.spi.storage.RunState;
import io.dataanaagent.spi.tool.AgentTool;
import io.dataanaagent.spi.tool.ExecutionContext;
import io.dataanaagent.spi.tool.TabularData;
import io.dataanaagent.spi.tool.ToolDefinition;
import io.dataanaagent.spi.tool.ToolRequest;
import io.dataanaagent.spi.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class JdbcStorageAndPluginsTest {

    @Test
    void jdbcRepositoryExecutesCanonicalSchemaEnforcesIdempotencyOptimisticLeaseAndModelCallUniqueKey() {
        String dbName = "agent_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try (HikariDataSource ds = JdbcRunRepository.createPooledDataSource(
                "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1", "sa", "", 4)) {
            JdbcRunRepository repo = new JdbcRunRepository(ds);
            repo.initializeSchema();

            Instant now = Instant.now();
            RunRecord draft = new RunRecord(
                    "run_jdbc_1", "tenant-1", "owner-1", "sess-1", "ecommerce", "standard", "v1",
                    "client-req-1", "fp-abc", null, "Analyze GMV", "{}", "{}", RunState.QUEUED, 0L,
                    null, null, now, now.plusSeconds(300), false, null, null, now, now);

            // 1) Idempotent create + same fingerprint replay
            RunRepository.CreateResult first = repo.createIdempotent(draft,
                    List.of(new RunRepository.EventDraft("status", "{\"state\":\"QUEUED\"}")));
            assertTrue(first.created());
            assertEquals(1, first.committedEvents().size());

            RunRepository.CreateResult replay = repo.createIdempotent(draft, List.of());
            assertFalse(replay.created());
            assertEquals("run_jdbc_1", replay.run().runId());

            // Different fingerprint with same clientRequestId MUST fail with IdempotencyConflictException
            RunRecord conflicting = new RunRecord(
                    "run_jdbc_2", "tenant-1", "owner-1", "sess-1", "ecommerce", "standard", "v1",
                    "client-req-1", "fp-DIFFERENT", null, "Different goal", "{}", "{}", RunState.QUEUED, 0L,
                    null, null, now, now.plusSeconds(300), false, null, null, now, now);
            assertThrows(RunRepository.IdempotencyConflictException.class,
                    () -> repo.createIdempotent(conflicting, List.of()));

            // 2) Lease acquisition, optimistic lock conflict, and expired lease takeover
            Optional<RunRecord> claimed = repo.claimLease("run_jdbc_1", "worker-A", now, now.plusSeconds(10));
            assertTrue(claimed.isPresent());
            assertEquals("worker-A", claimed.get().leaseOwner());
            assertEquals(1L, claimed.get().version());

            // Worker B cannot steal active lease
            assertTrue(repo.claimLease("run_jdbc_1", "worker-B", now.plusSeconds(5), now.plusSeconds(15)).isEmpty());

            // Worker B CAN reclaim once lease expires
            Optional<RunRecord> reclaimed = repo.claimLease("run_jdbc_1", "worker-B", now.plusSeconds(11), now.plusSeconds(40));
            assertTrue(reclaimed.isPresent());
            assertEquals("worker-B", reclaimed.get().leaseOwner());
            assertEquals(2L, reclaimed.get().version());

            // Stale worker A commit MUST fail with OptimisticLeaseLostException
            assertThrows(RunRepository.OptimisticLeaseLostException.class, () -> repo.commitTransition(
                    "run_jdbc_1", "worker-A", 1L, RunState.COMPLETED, "{}", "{}", null, null, "{}", true, List.of()));

            // Worker B commits cleanly with transactional event sequencing
            RunRepository.CommitResult committed = repo.commitTransition(
                    "run_jdbc_1", "worker-B", 2L, RunState.COMPLETED, "{}", "{}", null, null, "{\"ok\":true}", true,
                    List.of(new RunRepository.EventDraft("done", "{\"state\":\"COMPLETED\"}")));
            assertEquals(RunState.COMPLETED, committed.run().state());
            assertEquals(2L, committed.committedEvents().get(0).seq());

            // 3) uk_model_call_key deduplicates identical (run_id, decision_no, call_no, attempt)
            ModelCallAuditRecord call = new ModelCallAuditRecord(
                    "run_jdbc_1", 1, 1, 1, "PLAN", "v1", "p1", "hash1", "primary", "model-1",
                    "medium", null, 45L, 120L, 60L, 0L, new BigDecimal("0.0005"), "KNOWN", null, now);
            repo.recordModelCall(call);
            repo.recordModelCall(call); // duplicate must be silently deduplicated via uk_model_call_key
            assertEquals(1, repo.listModelCalls("run_jdbc_1").size());

            // 4) Single consistent pollSnapshot returns run + events + lastSeq
            Optional<RunRepository.RunPollSnapshot> snap = repo.pollSnapshot("run_jdbc_1", 0, 50);
            assertTrue(snap.isPresent());
            assertEquals(2L, snap.get().lastSeq());
            assertEquals(2, snap.get().newEvents().size());
        }
    }

    @Test
    void mcpToolAdapterExecutesReadOnlyToolsAndBlocksMutatingTools() {
        McpClient client = new McpClient() {
            @Override public List<McpToolDescriptor> listTools() { return List.of(); }
            @Override public McpCallResponse callTool(String toolName, Map<String, Object> arguments, Map<String, String> callerContext) {
                return new McpCallResponse(true, List.of("metric", "val"), List.of(List.of("orders", 42)), null, null, null);
            }
        };

        McpToolAdapter readOnly = new McpToolAdapter(client,
                new McpClient.McpToolDescriptor("query_metrics", "Read metrics", Map.of(), true));
        McpToolAdapter mutating = new McpToolAdapter(client,
                new McpClient.McpToolDescriptor("drop_table", "Dangerous op", Map.of(), false));

        ExecutionContext ctx = new ExecutionContext("r1", "t1", "u1", "s1", "demo", null, CancellationToken.none(), null, Map.of());
        ToolResult ok = readOnly.execute(ctx, new ToolRequest("mcp.query_metrics", "check", Map.of()));
        assertEquals(ToolResult.Status.READY, ok.status());
        assertEquals(1, ok.data().rowCount());

        ToolResult blocked = mutating.execute(ctx, new ToolRequest("mcp.drop_table", "drop", Map.of()));
        assertEquals(ToolResult.Status.FAILED, blocked.status());
        assertEquals("MCP_MUTATION_FORBIDDEN", blocked.errorCode());
    }

    @Test
    void jdbcAndInMemoryClaimLeaseRespectNextRunAtAndBlockSameNodeReentryAndHandleConcurrentIdempotency() throws Exception {
        String dbName = "agent_lease_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try (HikariDataSource ds = JdbcRunRepository.createPooledDataSource(
                "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1", "sa", "", 8)) {
            JdbcRunRepository jdbcRepo = new JdbcRunRepository(ds, Clock.systemUTC());
            jdbcRepo.initializeSchema();
            InMemoryRunRepository memRepo = new InMemoryRunRepository(Clock.systemUTC());

            Instant now = Instant.now();
            // Major-6: Delayed next_run_at must NOT be claimed early in either JDBC or InMemory
            for (RunRepository repo : List.of(jdbcRepo, memRepo)) {
                RunRecord delayed = new RunRecord(
                        "run_delay", "t1", "u1", "s1", "demo", "standard", "v1",
                        "req-delay", "fp-delay", null, "Delayed goal", "{}", "{}", RunState.QUEUED, 0L,
                        null, null, now.plusSeconds(60), now.plusSeconds(300), false, null, null, now, now);
                repo.createIdempotent(delayed, List.of());
                assertTrue(repo.claimLease("run_delay", "node-1", now, now.plusSeconds(30)).isEmpty(),
                        "Delayed run must not be claimed before next_run_at");

                // Once due, node-1 claims it; SAME node-1 must NOT re-enter unexpired lease!
                Optional<RunRecord> claimed = repo.claimLease("run_delay", "node-1", now.plusSeconds(61), now.plusSeconds(90));
                assertTrue(claimed.isPresent());
                assertTrue(repo.claimLease("run_delay", "node-1", now.plusSeconds(70), now.plusSeconds(100)).isEmpty(),
                        "Same nodeId must not re-enter an active unexpired lease");
            }

            // Major-6: Concurrent createIdempotent race with same clientRequestId -> 1 created, 1 replayed (no 500 error)
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                CountDownLatch ready = new CountDownLatch(4);
                CountDownLatch go = new CountDownLatch(1);
                List<Callable<RunRepository.CreateResult>> tasks = new java.util.ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    final int idx = i;
                    tasks.add(() -> {
                        ready.countDown();
                        go.await(2, TimeUnit.SECONDS);
                        RunRecord draft = new RunRecord(
                                "run_conc_" + idx, "t1", "u1", "s1", "demo", "standard", "v1",
                                "same-client-req", "same-fp", null, "Same goal", "{}", "{}", RunState.QUEUED, 0L,
                                null, null, now, now.plusSeconds(300), false, null, null, now, now);
                        return jdbcRepo.createIdempotent(draft, List.of());
                    });
                }
                List<Future<RunRepository.CreateResult>> futures = tasks.stream().map(pool::submit).toList();
                assertTrue(ready.await(2, TimeUnit.SECONDS));
                go.countDown();
                int createdCount = 0;
                String winnerRunId = null;
                for (Future<RunRepository.CreateResult> f : futures) {
                    RunRepository.CreateResult r = f.get(5, TimeUnit.SECONDS);
                    if (r.created()) createdCount++;
                    if (winnerRunId == null) winnerRunId = r.run().runId();
                    else assertEquals(winnerRunId, r.run().runId());
                }
                assertEquals(1, createdCount);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void asyncSqlToolExecutesConcurrentlyInBackgroundAndSupportsCancellation() throws Exception {
        CountDownLatch bgStarted = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        AgentTool slowDelegate = new AgentTool() {
            @Override public ToolDefinition definition() {
                return new ToolDefinition("sql.slow", "Slow SQL", Map.of(), Map.of(), true, false, List.of());
            }
            @Override public ToolResult execute(ExecutionContext context, ToolRequest request) {
                bgStarted.countDown();
                try {
                    allowFinish.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return ToolResult.failed("INTERRUPTED", "Cancelled");
                }
                context.cancellationToken().throwIfCancelled();
                return ToolResult.ready("done", new TabularData(List.of("v"), List.of(List.of(1)), null, "h2", "", false, Map.of()));
            }
        };

        try (AsyncSqlTool asyncTool = new AsyncSqlTool("sql.async", slowDelegate, 2, 50L)) {
            ExecutionContext ctx = new ExecutionContext("r1", "t1", "u1", "s1", "demo", null, CancellationToken.none(), null, Map.of());
            ToolResult submitted = asyncTool.execute(ctx, new ToolRequest("sql.async", "bg job", Map.of("sql", "SELECT 1")));
            assertEquals(ToolResult.Status.PENDING, submitted.status());
            // Truly running in background BEFORE poll() is called!
            assertTrue(bgStarted.await(2, TimeUnit.SECONDS), "AsyncSqlTool must start background execution on execute()");
            assertEquals(ToolResult.Status.PENDING, asyncTool.poll(ctx, submitted.remoteTicketId()).status());

            allowFinish.countDown();
            ToolResult finished = null;
            for (int i = 0; i < 40; i++) {
                finished = asyncTool.poll(ctx, submitted.remoteTicketId());
                if (finished.status() != ToolResult.Status.PENDING) break;
                Thread.sleep(25);
            }
            assertNotNull(finished);
            assertEquals(ToolResult.Status.READY, finished.status());

            // Test cancellation of a second running job
            CountDownLatch cancelStarted = new CountDownLatch(1);
            AgentTool hangingDelegate = new AgentTool() {
                @Override public ToolDefinition definition() {
                    return new ToolDefinition("sql.hang", "Hang", Map.of(), Map.of(), true, false, List.of());
                }
                @Override public ToolResult execute(ExecutionContext context, ToolRequest request) {
                    cancelStarted.countDown();
                    try { Thread.sleep(10_000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    return ToolResult.empty("never", null);
                }
            };
            try (AsyncSqlTool cancelTool = new AsyncSqlTool("sql.async2", hangingDelegate, 2, 50L)) {
                ToolResult sub2 = cancelTool.execute(ctx, new ToolRequest("sql.async2", "hang", Map.of()));
                assertTrue(cancelStarted.await(2, TimeUnit.SECONDS));
                assertTrue(cancelTool.cancel(ctx, sub2.remoteTicketId()));
                assertEquals(0, cancelTool.activeJobCount());
            }
        }
    }

    @Test
    void openAiProviderPropagatesCancellationAndPreservesInterruptWithoutRetryableFlag() throws Exception {
        CountDownLatch serverReceived = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            serverReceived.countDown();
            try { releaseServer.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            OpenAiCompatibleModelProvider provider = new OpenAiCompatibleModelProvider(
                    new OpenAiCompatibleModelProvider.Config("test-oai", baseUrl, "test-token", Duration.ofSeconds(2)));

            // 1) CancellationToken actively cancels in-flight HTTP call with retryable=false
            CancellationToken cancelToken = new CancellationToken();
            ModelRequest req = new ModelRequest(ModelTaskType.PLAN, "sys", "usr", 64, DataClass.SYNTHETIC, null, 5000, cancelToken);
            ExecutorService ex = Executors.newSingleThreadExecutor();
            try {
                Future<ModelException> fut = ex.submit(() -> assertThrows(ModelException.class, () -> provider.complete("m1", req)));
                assertTrue(serverReceived.await(2, TimeUnit.SECONDS));
                cancelToken.cancel("USER_CANCELLED");
                ModelException thrown = fut.get(2, TimeUnit.SECONDS);
                assertEquals("MODEL_CANCELLED", thrown.errorCode());
                assertFalse(thrown.retryable());
            } finally {
                ex.shutdownNow();
            }

            // 2) Thread.interrupt() preserves interrupt status and throws non-retryable MODEL_INTERRUPTED
            AtomicBoolean interruptPreserved = new AtomicBoolean(false);
            AtomicBoolean wasRetryable = new AtomicBoolean(true);
            Thread worker = new Thread(() -> {
                try {
                    provider.complete("m1", new ModelRequest(
                            ModelTaskType.PLAN, "sys", "usr", 64, DataClass.SYNTHETIC, null, 5000, CancellationToken.none()));
                } catch (ModelException me) {
                    wasRetryable.set(me.retryable());
                    interruptPreserved.set(Thread.currentThread().isInterrupted());
                }
            });
            worker.start();
            Thread.sleep(100);
            worker.interrupt();
            worker.join(2000);
            assertTrue(interruptPreserved.get(), "InterruptedException must restore Thread.currentThread().isInterrupted()");
            assertFalse(wasRetryable.get(), "MODEL_INTERRUPTED must be non-retryable");
        } finally {
            releaseServer.countDown();
            server.stop(0);
        }
    }

    @Test
    void realH2BlocksBackslashQuoteCrossTenantInjectionAndAllowsAnsiDoubledQuotes() throws Exception {
        String dbName = "h2_sec_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try (HikariDataSource ds = JdbcRunRepository.createPooledDataSource(
                "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1", "sa", "", 2)) {
            try (var conn = ds.getConnection(); var st = conn.createStatement()) {
                st.execute("CREATE TABLE orders (tenant_id VARCHAR(32), order_date VARCHAR(16), region VARCHAR(64), amount DOUBLE)");
                st.execute("INSERT INTO orders VALUES ('acme', '2026-12-01', 'O''Brien', 100.0)");
                st.execute("INSERT INTO orders VALUES ('victim', '2026-12-01', 'SECRET_REGION', 9999.0)");
            }
            DatasetDefinition ordersDs = new DatasetDefinition(
                    "orders", "orders", "h2", "Orders", "order_date", "yyyy-MM-dd", "tenant_id", 31, true, true,
                    List.of(
                            new DatasetDefinition.ColumnDefinition("tenant_id", "VARCHAR", "Tenant", true, false, List.of()),
                            new DatasetDefinition.ColumnDefinition("order_date", "VARCHAR", "Date", true, true, List.of()),
                            new DatasetDefinition.ColumnDefinition("region", "VARCHAR", "Region", true, true, List.of()),
                            new DatasetDefinition.ColumnDefinition("amount", "DOUBLE", "Amount", false, false, List.of())
                    )
            );
            DomainContext domainCtx = new DomainContext("sec", "Sec", "Sec", "UTC",
                    List.of(ordersDs), List.of(), List.of(), List.of(), List.of(), List.of(), Map.of());
            JdbcReadOnlySqlTool tool = new JdbcReadOnlySqlTool("sql.query", "h2", ds, new SqlSafetyValidator(), 500, 10);
            ExecutionContext execCtx = new ExecutionContext("r1", "acme", "u1", "s1", "sec", domainCtx, CancellationToken.none(), null, Map.of());

            // Backslash-quote injection MUST be blocked before reaching H2 (zero victim rows leaked!)
            ToolResult attack = tool.execute(execCtx, new ToolRequest("sql.query", "attack", Map.of(
                    "sql", "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' AND region = 'x\\' OR 1=1 -- ' LIMIT 10")));
            assertEquals(ToolResult.Status.FAILED, attack.status());
            assertEquals("SQL_VALIDATION_FAILED", attack.errorCode());

            // Valid ANSI '' query executes cleanly on H2 and returns only acme's row
            ToolResult legit = tool.execute(execCtx, new ToolRequest("sql.query", "legit", Map.of(
                    "sql", "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' AND region = 'O''Brien' LIMIT 10")));
            assertEquals(ToolResult.Status.READY, legit.status());
            assertEquals(1, legit.data().rowCount());
            assertEquals("O'Brien", legit.data().rows().get(0).get(0));

            // Round-3 real H2 verification: nested subqueries inside non-SELECT outer parens blocked before H2 execution
            ToolResult poc1 = tool.execute(execCtx, new ToolRequest("sql.query", "poc1", Map.of(
                    "sql", "SELECT (0 + (SELECT MAX(o.amount) FROM orders o WHERE o.region = 'SECRET_REGION')) AS leaked "
                            + "FROM orders o WHERE o.tenant_id = 'acme' AND o.order_date = '2026-12-01' LIMIT 10")));
            assertEquals(ToolResult.Status.FAILED, poc1.status());
            assertEquals("SQL_VALIDATION_FAILED", poc1.errorCode());

            ToolResult poc2 = tool.execute(execCtx, new ToolRequest("sql.query", "poc2", Map.of(
                    "sql", "SELECT o.region FROM orders o WHERE o.tenant_id = 'acme' AND o.order_date = '2026-12-01' "
                            + "AND (1 = 1 AND EXISTS (SELECT 1 FROM orders o WHERE o.region = 'SECRET_REGION')) LIMIT 10")));
            assertEquals(ToolResult.Status.FAILED, poc2.status());
            assertEquals("SQL_VALIDATION_FAILED", poc2.errorCode());

            // Legitimate tenant-bound nested subquery executes cleanly on H2 returning only acme's max (100.0, not victim's 9999.0)
            ToolResult legitNested = tool.execute(execCtx, new ToolRequest("sql.query", "legit-nested", Map.of(
                    "sql", "SELECT (0 + (SELECT MAX(o2.amount) FROM orders o2 WHERE o2.tenant_id = 'acme' AND o2.order_date = '2026-12-01')) AS max_amt "
                            + "FROM orders o WHERE o.tenant_id = 'acme' AND o.order_date = '2026-12-01' LIMIT 10")));
            assertEquals(ToolResult.Status.READY, legitNested.status());
            assertEquals(1, legitNested.data().rowCount());
            assertEquals(100.0, ((Number) legitNested.data().rows().get(0).get(0)).doubleValue(), 0.001);
        }
    }
}
