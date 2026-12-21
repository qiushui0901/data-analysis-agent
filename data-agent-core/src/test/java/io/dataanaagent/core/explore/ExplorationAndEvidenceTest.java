package io.dataanaagent.core.explore;

import io.dataanaagent.core.evidence.EvidenceItem;
import io.dataanaagent.core.evidence.EvidenceReusePolicy;
import io.dataanaagent.core.evidence.ResultReviewer;
import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.core.model.BudgetLedger;
import io.dataanaagent.core.model.ModelRegistry;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.core.model.RoutingPolicy;
import io.dataanaagent.core.prompt.PromptAssembler;
import io.dataanaagent.core.sql.ControlledSqlExecutor;
import io.dataanaagent.core.sql.SqlSafetyValidator;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.domain.DatasetDefinition;
import io.dataanaagent.spi.domain.DomainContext;
import io.dataanaagent.spi.model.DataClass;
import io.dataanaagent.spi.model.ModelCapabilities;
import io.dataanaagent.spi.model.ModelProvider;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelResponse;
import io.dataanaagent.spi.model.ModelTaskType;
import io.dataanaagent.spi.model.ModelUsage;
import io.dataanaagent.spi.security.AuthorizationProvider;
import io.dataanaagent.spi.tool.AgentTool;
import io.dataanaagent.spi.tool.ExecutionContext;
import io.dataanaagent.spi.tool.TabularData;
import io.dataanaagent.spi.tool.ToolDefinition;
import io.dataanaagent.spi.tool.ToolRequest;
import io.dataanaagent.spi.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ExplorationAndEvidenceTest {

    private static DomainContext domain() {
        DatasetDefinition ds = new DatasetDefinition(
                "metrics", "metrics", "h2", "Metrics table",
                "stat_date", "yyyy-MM-dd", null, 31, true, true, List.of());
        return new DomainContext("generic", "Generic", "Generic domain", "UTC",
                List.of(ds), List.of(), List.of(), List.of(), List.of(), List.of(), Map.of());
    }

    @Test
    void supportsParallelSyncAlongsideAsyncToolSqlRepairCrossModelReviewAndCancellation() {
        AtomicInteger plannerTurn = new AtomicInteger(0);
        AtomicBoolean reviewerCalledWithDifferentModel = new AtomicBoolean(false);
        AtomicBoolean syncToolRan = new AtomicBoolean(false);
        AtomicBoolean asyncToolPolled = new AtomicBoolean(false);

        ModelProvider plannerModel = new ModelProvider() {
            @Override public String providerId() { return "planner"; }
            @Override public ModelResponse complete(String modelId, ModelRequest request) {
                int turn = plannerTurn.incrementAndGet();
                String text;
                if (turn == 1) {
                    // Turn 1: submit async tool + attach parallelSync read-only tool with broken SQL (missing date filter) to test SQL_REPAIR!
                    text = """
                            {"action":"CALL_TOOL","tool":"async.warehouse","purpose":"Heavy cohort query",
                             "args":{"sql":"SELECT region, current_val, baseline_val FROM metrics WHERE stat_date = '2026-12-20' LIMIT 10"},
                             "parallelSync":{"tool":"sync.fast","args":{"sql":"SELECT region FROM metrics"}}}
                            """;
                } else {
                    text = "{\"action\":\"FINISH\",\"summary\":\"Both async and parallel sync evidence collected.\"}";
                }
                return new ModelResponse(text, modelId, new ModelUsage(50L, 40L, 0L), "stop", 5L);
            }
        };

        ModelProvider reviewerAndRepairModel = new ModelProvider() {
            @Override public String providerId() { return "reviewer"; }
            @Override public ModelResponse complete(String modelId, ModelRequest request) {
                if (request.taskType() == ModelTaskType.VERIFY) {
                    assertEquals("model-reviewer", modelId);
                    reviewerCalledWithDifferentModel.set(true);
                    return new ModelResponse("{\"status\":\"PASS\",\"issues\":[],\"remainingGoal\":\"\"}",
                            modelId, new ModelUsage(30L, 20L, 0L), "stop", 5L);
                }
                if (request.taskType() == ModelTaskType.SQL_REPAIR) {
                    // Fix missing date filter
                    return new ModelResponse("SELECT region, current_val, baseline_val FROM metrics WHERE stat_date = '2026-12-20' LIMIT 10",
                            modelId, new ModelUsage(30L, 20L, 0L), "stop", 5L);
                }
                return new ModelResponse("{}", modelId, new ModelUsage(10L, 10L, 0L), "stop", 5L);
            }
        };

        RoutingPolicy policy = RoutingPolicy.builder("v1")
                .route(ModelTaskType.PLAN, List.of("planner", "reviewer"))
                .route(ModelTaskType.REPLAN, List.of("planner", "reviewer"))
                .route(ModelTaskType.ROOT_CAUSE_ANALYSIS, List.of("planner", "reviewer"))
                .route(ModelTaskType.SQL_REPAIR, List.of("reviewer", "planner"))
                .route(ModelTaskType.VERIFY, List.of("reviewer", "planner"))
                .build();
        ModelRegistry registry = new ModelRegistry(policy);
        registry.register(new ModelCapabilities("planner", "model-planner", 32768, 4096, true, true,
                Set.of("low", "medium", "high"), Set.of(DataClass.AGGREGATE), 2, 10_000, null, null, null), plannerModel);
        registry.register(new ModelCapabilities("reviewer", "model-reviewer", 32768, 4096, true, true,
                Set.of("low", "medium", "high"), Set.of(DataClass.AGGREGATE), 2, 10_000, null, null, null), reviewerAndRepairModel);

        ModelRouter router = new ModelRouter(registry);
        PromptAssembler prompts = new PromptAssembler();
        SqlSafetyValidator validator = new SqlSafetyValidator();

        AgentTool asyncTool = new AgentTool() {
            @Override public ToolDefinition definition() {
                return new ToolDefinition("async.warehouse", "Async warehouse", Map.of(), Map.of(), true, true, List.of("tool:async"));
            }
            @Override public ToolResult execute(ExecutionContext ctx, ToolRequest req) {
                return ToolResult.pending("Async job", "ticket-42", 100L, Map.of());
            }
            @Override public ToolResult poll(ExecutionContext ctx, String ticketId) {
                asyncToolPolled.set(true);
                TabularData data = new TabularData(
                        List.of("region", "current_val", "baseline_val"),
                        List.of(List.of("EU", 100.0, 200.0), List.of("NA", 300.0, 290.0)),
                        null, "async", "2026-12-20", false, Map.of());
                return ToolResult.ready("Async cohort", data);
            }
        };

        AgentTool syncTool = new AgentTool() {
            @Override public ToolDefinition definition() {
                return new ToolDefinition("sync.fast", "Fast sync SQL", Map.of(), Map.of(), true, false, List.of("tool:sync"));
            }
            @Override public ToolResult execute(ExecutionContext ctx, ToolRequest req) {
                syncToolRan.set(true);
                TabularData data = new TabularData(
                        List.of("region", "current_val", "baseline_val"),
                        List.of(List.of("EU", 50.0, 80.0)),
                        req.stringArg("sql"), "sync", "2026-12-20", false, Map.of());
                return ToolResult.ready("Parallel sync result", data);
            }
        };

        AutonomousExplorer explorer = new AutonomousExplorer(
                new ExplorationPlanner(router, prompts),
                new ControlledSqlExecutor(validator, router, prompts),
                new ResultReviewer(router, prompts),
                Map.of("async.warehouse", asyncTool, "sync.fast", syncTool),
                AuthorizationProvider.allowAll(),
                Clock.systemUTC()
        );

        ExplorationState state = new ExplorationState();
        state.domainId = "generic";
        state.originalQuestion = "Compare metrics by region";
        BudgetLedger budget = new BudgetLedger(14, 65536, 60000);
        ExecutionContext execCtx = new ExecutionContext(
                "run-1", "t1", "u1", "s1", "generic", domain(), CancellationToken.none(), budget.snapshot(), Map.of());

        // Step 1: submit async tool & stage parallelSync
        explorer.advanceOneStep(execCtx, state, List.of(), budget, null, null);
        assertEquals("WAITING_TOOL", state.status);
        assertEquals("ticket-42", state.pendingAsyncTicketId);
        assertEquals("sync.fast", state.parallelSyncTool);
        assertTrue(reviewerCalledWithDifferentModel.get());

        // Step 2: run synchronous tool alongside in-flight async ticket (also triggers SQL_REPAIR!)
        explorer.runAlongsideAsyncTool(execCtx, state, budget, null, null);
        assertTrue(syncToolRan.get());
        assertEquals("WAITING_TOOL", state.status, "Async wait status must remain intact after parallel sync tool");
        assertEquals("ticket-42", state.pendingAsyncTicketId);
        assertEquals(1, state.evidence.size());
        assertTrue(state.trace.stream().anyMatch(t -> t.startsWith("SQL_REPAIRED:")));

        // Major-9: Verify throwing synchronous tool in runAlongsideAsyncTool is isolated and preserves WAITING_TOOL!
        AgentTool crashingSync = new AgentTool() {
            @Override public ToolDefinition definition() {
                return new ToolDefinition("sync.crash", "Crashing sync", Map.of(), Map.of(), true, false, List.of("tool:sync"));
            }
            @Override public ToolResult execute(ExecutionContext ctx, ToolRequest req) {
                throw new RuntimeException("simulated sync backend crash");
            }
        };
        AutonomousExplorer crashExplorer = new AutonomousExplorer(
                new ExplorationPlanner(router, prompts),
                new ControlledSqlExecutor(validator, router, prompts),
                new ResultReviewer(router, prompts),
                Map.of("async.warehouse", asyncTool, "sync.crash", crashingSync),
                AuthorizationProvider.allowAll(),
                Clock.systemUTC()
        );
        state.parallelSyncTool = "sync.crash";
        state.parallelSyncArgs = Map.of("x", "1");
        crashExplorer.runAlongsideAsyncTool(execCtx, state, budget, null, null);
        assertEquals("WAITING_TOOL", state.status);
        assertEquals("ticket-42", state.pendingAsyncTicketId);
        assertTrue(state.dataGaps.stream().anyMatch(g -> g.contains("simulated sync backend crash")));

        // Step 3: poll async tool completion
        ToolResult pollRes = explorer.pollPendingAsyncTool(execCtx, state, null);
        assertEquals(ToolResult.Status.READY, pollRes.status());
        assertTrue(asyncToolPolled.get());
        assertEquals("RUNNING", state.status);
        assertEquals(2, state.evidence.size());

        // Step 4: finish and build structured report with attribution insights
        explorer.advanceOneStep(execCtx, state, List.of(), budget, null, null);
        assertEquals("COMPLETED", state.status);
        StructuredReport report = explorer.buildReport("run-1", state);
        assertFalse(report.conclusions().isEmpty());
        assertEquals(2, report.sources().size());

        // Verify cooperative cancellation throws immediately
        CancellationToken cancelled = new CancellationToken();
        cancelled.cancel("TEST_CANCEL");
        ExecutionContext cancelledCtx = new ExecutionContext(
                "run-2", "t1", "u1", "s1", "generic", domain(), cancelled, budget.snapshot(), Map.of());
        ExplorationState state2 = new ExplorationState();
        state2.domainId = "generic";
        assertThrows(CancellationToken.CancelledException.class,
                () -> explorer.advanceOneStep(cancelledCtx, state2, List.of(), budget, null, null));
    }

    @Test
    void evidenceReusePolicyChecksFreshnessScopeAndPermissions() {
        EvidenceReusePolicy policy = new EvidenceReusePolicy(Duration.ofHours(24), Clock.systemUTC());
        TabularData table = new TabularData(List.of("k", "v"), List.of(List.of("a", 1)), null, "h2", "2026-12-20", false, Map.of());
        EvidenceItem fresh = new EvidenceItem("E1", "sql.query", "Summary", table, Instant.now(),
                false, null, null, List.of("tool:sql.query"), Map.of());
        EvidenceItem stale = new EvidenceItem("E2", "sql.query", "Old", table, Instant.now().minus(Duration.ofHours(48)),
                false, null, null, List.of("tool:sql.query"), Map.of());

        List<EvidenceItem> reused = policy.selectReusable("t1", "u1", "demo", "run-prev",
                "Show revenue on 2026-12-20", "Why did that drop on 2026-12-20?", null,
                List.of(fresh, stale), AuthorizationProvider.allowAll());
        assertEquals(1, reused.size());
        assertTrue(reused.get(0).reused());
        assertEquals("run-prev", reused.get(0).reusedFromRunId());

        // Revoked permission blocks reuse
        List<EvidenceItem> denied = policy.selectReusable("t1", "u1", "demo", "run-prev",
                "Show revenue on 2026-12-20", "Why did that drop on 2026-12-20?", null,
                List.of(fresh), (t, o, d, p, s) -> false);
        assertTrue(denied.isEmpty());

        // Broadening to a new date blocks reuse
        List<EvidenceItem> newDate = policy.selectReusable("t1", "u1", "demo", "run-prev",
                "Show revenue on 2026-12-20", "Compare with 2026-12-18", null,
                List.of(fresh), AuthorizationProvider.allowAll());
        assertTrue(newDate.isEmpty());
    }
}
