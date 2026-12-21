package io.dataanaagent.examples;

import io.dataanaagent.core.evidence.ResultReviewer;
import io.dataanaagent.core.explore.AutonomousExplorer;
import io.dataanaagent.core.explore.ExplorationPlanner;
import io.dataanaagent.core.model.ModelRegistry;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.core.model.RoutingPolicy;
import io.dataanaagent.core.prompt.PromptAssembler;
import io.dataanaagent.core.sql.ControlledSqlExecutor;
import io.dataanaagent.core.sql.SqlSafetyValidator;
import io.dataanaagent.plugins.model.MockModelProvider;
import io.dataanaagent.plugins.storage.memory.InMemoryRunRepository;
import io.dataanaagent.plugins.storage.memory.InMemorySessionStore;
import io.dataanaagent.plugins.tool.csv.CsvH2TableLoader;
import io.dataanaagent.runtime.coordinator.AgentRuntime;
import io.dataanaagent.runtime.session.ConversationManager;
import io.dataanaagent.runtime.stream.EventStreamService;
import io.dataanaagent.semantic.DeclarativeDomainProvider;
import io.dataanaagent.semantic.SemanticModel;
import io.dataanaagent.semantic.YamlSemanticLoader;
import io.dataanaagent.spi.domain.DomainProvider;
import io.dataanaagent.spi.model.DataClass;
import io.dataanaagent.spi.model.ModelCapabilities;
import io.dataanaagent.spi.model.ModelTaskType;
import io.dataanaagent.spi.security.AuthorizationProvider;
import io.dataanaagent.spi.storage.RunRecord;
import io.dataanaagent.spi.storage.RunState;
import io.dataanaagent.spi.storage.StepRecord;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression suite covering Major-4 (multi-turn filter inheritance + EvidenceReusePolicy wiring),
 * Major-5 (cancelRun/answerClarification authorization + LEASE_LOST safety), and Minor-3 (StepRecord metadata preservation).
 */
class RuntimeHardeningRegressionTest {

    @Test
    void multiTurnFilterInheritanceEditResetEvidenceReuseAuthAndStepMetadataPreservation() throws Exception {
        Path root = DataAgentQuickStartMain.resolveProjectRoot();
        SemanticModel ecomModel = YamlSemanticLoader.loadFromDirectory(root.resolve("examples/ecommerce"));
        DataSource ecomDs = CsvH2TableLoader.loadDirectory(root.resolve("examples/ecommerce/data"));

        SqlSafetyValidator validator = new SqlSafetyValidator();
        DomainRoutedSqlTool sqlTool = new DomainRoutedSqlTool(validator)
                .registerDomainDataSource("ecommerce", ecomDs);

        AtomicReference<String> lastPromptSeen = new AtomicReference<>("");
        MockModelProvider planner = new MockModelProvider("planner", (model, req) -> {
            lastPromptSeen.set(req.userPrompt());
            if (req.userPrompt().contains("evidenceCount: 1")) {
                return "{\"action\":\"FINISH\",\"summary\":\"Answered using verified evidence.\"}";
            }
            if (req.userPrompt().contains("need_clarify")) {
                return "{\"action\":\"CLARIFY\",\"missing\":\"region\",\"question\":\"Which region?\"}";
            }
            return """
                    {"action":"CALL_TOOL","tool":"sql.query","purpose":"Check GMV on 2026-12-20",
                     "args":{"sql":"SELECT region, SUM(order_amount) AS gmv FROM orders WHERE order_date = '2026-12-20' AND status = 'PAID' GROUP BY region"}}
                    """;
        });
        MockModelProvider reviewer = new MockModelProvider("reviewer",
                (m, r) -> "{\"status\":\"PASS\",\"issues\":[],\"remainingGoal\":\"\"}");

        RoutingPolicy policy = RoutingPolicy.builder("hardening-v1")
                .route(ModelTaskType.PLAN, List.of("p", "r"))
                .route(ModelTaskType.REPLAN, List.of("p", "r"))
                .route(ModelTaskType.ROOT_CAUSE_ANALYSIS, List.of("p", "r"))
                .route(ModelTaskType.VERIFY, List.of("r", "p"))
                .build();
        ModelRegistry reg = new ModelRegistry(policy);
        reg.register(new ModelCapabilities("p", "planner-1", 32768, 4096, true, true,
                Set.of("low", "medium", "high"), Set.of(DataClass.AGGREGATE), 4, 10000, null, null, null), planner);
        reg.register(new ModelCapabilities("r", "reviewer-1", 32768, 4096, true, true,
                Set.of("low", "medium", "high"), Set.of(DataClass.AGGREGATE), 4, 10000, null, null, null), reviewer);

        ModelRouter router = new ModelRouter(reg);
        PromptAssembler prompts = new PromptAssembler(root.resolve("prompts"), "core-v0.1");
        AutonomousExplorer explorer = new AutonomousExplorer(
                new ExplorationPlanner(router, prompts),
                new ControlledSqlExecutor(validator, router, prompts),
                new ResultReviewer(router, prompts),
                Map.of("sql.query", sqlTool),
                AuthorizationProvider.allowAll(),
                Clock.systemUTC()
        );

        InMemoryRunRepository repo = new InMemoryRunRepository();
        EventStreamService stream = new EventStreamService(repo);
        ConversationManager conv = new ConversationManager(new InMemorySessionStore());
        Map<String, DomainProvider> domains = Map.of("ecommerce", new DeclarativeDomainProvider(ecomModel));

        try (AgentRuntime runtime = new AgentRuntime(
                repo, explorer, domains, Map.of("sql.query", sqlTool),
                AuthorizationProvider.allowAll(), conv, stream, Duration.ofSeconds(30),
                null, router.policyVersion(), Clock.systemUTC()
        )) {
            // Turn 1: initial run with region=EU filter
            RunRecord run1 = runtime.createRun(new AgentRuntime.CreateRunRequest(
                    "t1", "alice", "sess-multi", "ecommerce",
                    "Check GMV on 2026-12-20", "standard", "req-1", null, Map.of("region", "EU"), false));
            run1 = runtime.runToTerminalOrWait(run1.runId(), "w1", 8);
            assertEquals(RunState.COMPLETED, run1.state());

            // Minor-3: StepRecord must preserve non-empty argsHash and readOnly=true after completion
            List<StepRecord> steps = repo.listSteps(run1.runId());
            assertEquals(1, steps.size());
            assertFalse(steps.get(0).argsHash().isBlank(), "StepRecord.argsHash must be preserved after onToolDone");
            assertTrue(steps.get(0).readOnly());

            // Turn 2 (Major-4): follow-up run inherits region=EU, edits currency=USD, AND reuses E1 evidence!
            RunRecord run2 = runtime.createRun(new AgentRuntime.CreateRunRequest(
                    "t1", "alice", "sess-multi", "ecommerce",
                    "Why did that drop on 2026-12-20?", "standard", "req-2", run1.runId(),
                    Map.of("currency", "USD"), false));
            run2 = runtime.runToTerminalOrWait(run2.runId(), "w1", 8);
            assertEquals(RunState.COMPLETED, run2.state());
            assertTrue(lastPromptSeen.get().contains("activeFilters: {region=EU, currency=USD}"),
                    "Planner must receive inherited and edited activeFilters");
            assertTrue(lastPromptSeen.get().contains("evidenceCount: 1"),
                    "Follow-up run must reuse verified parent evidence via EvidenceReusePolicy");
            // Because E1 was reused, Turn 2 finished without needing a new SQL tool execution!
            assertTrue(repo.listSteps(run2.runId()).isEmpty());

            // Turn 3 (Major-4): resetSession=true clears prior filters and reused evidence
            RunRecord run3 = runtime.createRun(new AgentRuntime.CreateRunRequest(
                    "t1", "alice", "sess-multi", "ecommerce",
                    "Check GMV on 2026-12-20", "standard", "req-3", null, Map.of(), true));
            run3 = runtime.runToTerminalOrWait(run3.runId(), "w1", 8);
            assertEquals(RunState.COMPLETED, run3.state());
            assertFalse(lastPromptSeen.get().contains("region=EU"), "Reset session must clear old filters");

            // Major-5: Ownership & authorization enforcement on answerClarification and cancelRun
            RunRecord clarifyRun = runtime.createRun(new AgentRuntime.CreateRunRequest(
                    "t1", "alice", "sess-auth", "ecommerce",
                    "need_clarify", "standard", "req-clarify", null, Map.of(), true));
            clarifyRun = runtime.runToTerminalOrWait(clarifyRun.runId(), "w1", 4);
            assertEquals(RunState.WAITING_USER, clarifyRun.state());

            final String clarifyRunId = clarifyRun.runId();
            final String qid = clarifyRun.pendingQuestionId();
            assertThrows(SecurityException.class,
                    () -> runtime.answerClarification(clarifyRunId, "t1", "bob", qid, "EU"));
            assertThrows(SecurityException.class,
                    () -> runtime.cancelRun(clarifyRunId, "t1", "bob"));

            // Owner CAN cancel cleanly
            RunRecord cancelled = runtime.cancelRun(clarifyRunId, "t1", "alice");
            assertEquals(RunState.CANCELLED, cancelled.state());
        } finally {
            stream.close();
        }
    }

    @Test
    void leaseLostDoesNotOverwriteNewLeaseHolderToCancelled() throws Exception {
        Path root = DataAgentQuickStartMain.resolveProjectRoot();
        SemanticModel ecomModel = YamlSemanticLoader.loadFromDirectory(root.resolve("examples/ecommerce"));

        // Model provider that simulates a slow step while another worker steals the expired lease
        InMemoryRunRepository repo = new InMemoryRunRepository();
        AtomicReference<String> activeRunId = new AtomicReference<>();

        MockModelProvider slowPlanner = new MockModelProvider("slow", (model, req) -> {
            // Simulate lease loss: bump version & assign lease to worker-2 mid-step, then throw CancelledException("LEASE_LOST")
            String runId = activeRunId.get();
            Optional<RunRecord> reclaimed = repo.claimLease(runId, "worker-2",
                    java.time.Instant.now().plusSeconds(120), java.time.Instant.now().plusSeconds(180));
            assertTrue(reclaimed.isPresent());
            throw new io.dataanaagent.spi.control.CancellationToken.CancelledException("LEASE_LOST");
        });

        RoutingPolicy policy = RoutingPolicy.builder("lease-v1")
                .route(ModelTaskType.PLAN, List.of("p"))
                .route(ModelTaskType.ROOT_CAUSE_ANALYSIS, List.of("p"))
                .build();
        ModelRegistry reg = new ModelRegistry(policy);
        reg.register(new ModelCapabilities("p", "slow-1", 32768, 4096, true, true,
                Set.of("low", "medium", "high"), Set.of(DataClass.AGGREGATE), 4, 10000, null, null, null), slowPlanner);

        AutonomousExplorer explorer = new AutonomousExplorer(
                new ExplorationPlanner(new ModelRouter(reg), new PromptAssembler()),
                new ControlledSqlExecutor(new SqlSafetyValidator(), null, null),
                null, Map.of(), AuthorizationProvider.allowAll(), Clock.systemUTC()
        );

        try (AgentRuntime runtime = new AgentRuntime(
                repo, explorer, Map.of("ecommerce", new DeclarativeDomainProvider(ecomModel)),
                Map.of(), AuthorizationProvider.allowAll(), null, null,
                Duration.ofSeconds(10), null, "lease-v1", Clock.systemUTC()
        )) {
            RunRecord created = runtime.createRun(new AgentRuntime.CreateRunRequest(
                    "t1", "alice", "s1", "ecommerce", "Check GMV", "standard", "req-lease", null, Map.of(), false));
            activeRunId.set(created.runId());

            // Worker-1 hits LEASE_LOST -> MUST return empty and NOT mark run CANCELLED!
            Optional<RunRecord> res = runtime.advanceOnce(created.runId(), "worker-1");
            assertTrue(res.isEmpty());

            RunRecord current = repo.findRun(created.runId()).orElseThrow();
            assertEquals(RunState.RUNNING, current.state(), "LEASE_LOST must never overwrite run to CANCELLED");
            assertEquals("worker-2", current.leaseOwner(), "New lease holder must remain intact");
        }
    }
}
