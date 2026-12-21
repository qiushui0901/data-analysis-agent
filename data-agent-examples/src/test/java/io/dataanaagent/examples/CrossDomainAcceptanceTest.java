package io.dataanaagent.examples;

import io.dataanaagent.core.evidence.ResultReviewer;
import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.core.explore.AutonomousExplorer;
import io.dataanaagent.core.explore.ExplorationPlanner;
import io.dataanaagent.core.model.ModelRegistry;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.core.model.RoutingPolicy;
import io.dataanaagent.core.prompt.PromptAssembler;
import io.dataanaagent.core.sql.ControlledSqlExecutor;
import io.dataanaagent.core.sql.SqlSafetyValidator;
import io.dataanaagent.learning.RunEvaluator;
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
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class CrossDomainAcceptanceTest {

    @Test
    void singleAgentRuntimeRunsEcommerceAndSaasDomainsWithoutCoreCodeChanges() throws Exception {
        Path root = DataAgentQuickStartMain.resolveProjectRoot();
        SemanticModel ecomModel = YamlSemanticLoader.loadFromDirectory(root.resolve("examples/ecommerce"));
        SemanticModel saasModel = YamlSemanticLoader.loadFromDirectory(root.resolve("examples/saas"));

        DataSource ecomDs = CsvH2TableLoader.loadDirectory(root.resolve("examples/ecommerce/data"));
        DataSource saasDs = CsvH2TableLoader.loadDirectory(root.resolve("examples/saas/data"));

        SqlSafetyValidator validator = new SqlSafetyValidator();
        DomainRoutedSqlTool sqlTool = new DomainRoutedSqlTool(validator)
                .registerDomainDataSource("ecommerce", ecomDs)
                .registerDomainDataSource("saas", saasDs);

        MockModelProvider planner = new MockModelProvider("planner", (model, req) -> {
            boolean isEcom = req.systemPrompt().contains("(id=ecommerce");
            boolean doneQuery = req.userPrompt().contains("evidenceCount: 1");
            if (isEcom) {
                if (!doneQuery) {
                    return """
                            {"action":"CALL_TOOL","tool":"sql.query","purpose":"GMV attribution by region",
                             "args":{"sql":"SELECT region, SUM(CASE WHEN order_date = '2026-12-20' AND status = 'PAID' THEN order_amount ELSE 0 END) AS current_gmv, SUM(CASE WHEN order_date = '2026-12-19' AND status = 'PAID' THEN order_amount ELSE 0 END) AS baseline_gmv FROM orders WHERE order_date BETWEEN '2026-12-19' AND '2026-12-20' GROUP BY region ORDER BY region"}}
                            """;
                }
                return "{\"action\":\"FINISH\",\"summary\":\"E-Commerce GMV dropped on 2026-12-20 driven by EU (-730 USD).\"}";
            } else {
                if (!doneQuery) {
                    return """
                            {"action":"CALL_TOOL","tool":"sql.query","purpose":"MRR comparison by plan tier",
                             "args":{"sql":"SELECT plan_tier, SUM(CASE WHEN snapshot_date = '2026-12-20' AND status = 'ACTIVE' THEN monthly_usd ELSE 0 END) AS current_mrr, SUM(CASE WHEN snapshot_date = '2026-11-30' AND status = 'ACTIVE' THEN monthly_usd ELSE 0 END) AS baseline_mrr FROM subscriptions WHERE snapshot_date BETWEEN '2026-11-30' AND '2026-12-20' GROUP BY plan_tier ORDER BY plan_tier"}}
                            """;
                }
                return "{\"action\":\"FINISH\",\"summary\":\"SaaS Active MRR declined driven by ENTERPRISE churn (-2200 USD).\"}";
            }
        });
        MockModelProvider reviewer = new MockModelProvider("reviewer",
                (m, r) -> "{\"status\":\"PASS\",\"issues\":[],\"remainingGoal\":\"\"}");

        RoutingPolicy policy = RoutingPolicy.builder("cross-domain-v1")
                .route(ModelTaskType.PLAN, List.of("p", "r"))
                .route(ModelTaskType.REPLAN, List.of("p", "r"))
                .route(ModelTaskType.ROOT_CAUSE_ANALYSIS, List.of("p", "r"))
                .route(ModelTaskType.SQL_REPAIR, List.of("r", "p"))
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

        Map<String, DomainProvider> domains = Map.of(
                "ecommerce", new DeclarativeDomainProvider(ecomModel),
                "saas", new DeclarativeDomainProvider(saasModel)
        );

        try (AgentRuntime runtime = new AgentRuntime(
                repo, explorer, domains, Map.of("sql.query", sqlTool),
                AuthorizationProvider.allowAll(), conv, stream, Duration.ofSeconds(30),
                null, router.policyVersion(), Clock.systemUTC()
        )) {
            // 1. E-Commerce Run
            RunRecord ecomRun = runtime.createRun(new AgentRuntime.CreateRunRequest(
                    "t1", "u1", "s1", "ecommerce",
                    "Why did GMV drop on 2026-12-20 vs 2026-12-19?", "standard", "req-e1", null, Map.of(), false));
            ecomRun = runtime.runToTerminalOrWait(ecomRun.runId(), "w1", 8);
            assertEquals(RunState.COMPLETED, ecomRun.state());
            StructuredReport ecomReport = runtime.extractReport(ecomRun);
            assertTrue(ecomReport.rawFallbackText().contains("EU"));
            assertTrue(new RunEvaluator().evaluate(new RunEvaluator.EvaluationInput(
                    ecomRun.runId(), "ecommerce", ecomReport, 2, 1, false, false, false, false)).passed());

            // 2. SaaS Run on the EXACT SAME AgentRuntime & AutonomousExplorer
            RunRecord saasRun = runtime.createRun(new AgentRuntime.CreateRunRequest(
                    "t1", "u1", "s1", "saas",
                    "Why did active MRR decline between 2026-11-30 and 2026-12-20?", "standard", "req-s1", null, Map.of(), false));
            saasRun = runtime.runToTerminalOrWait(saasRun.runId(), "w1", 8);
            assertEquals(RunState.COMPLETED, saasRun.state());
            StructuredReport saasReport = runtime.extractReport(saasRun);
            assertTrue(saasReport.rawFallbackText().contains("ENTERPRISE"));
            assertTrue(new RunEvaluator().evaluate(new RunEvaluator.EvaluationInput(
                    saasRun.runId(), "saas", saasReport, 2, 1, false, false, false, false)).passed());
        } finally {
            stream.close();
        }
    }

    @Test
    void coreAndRuntimeModulesContainZeroDomainSpecificHardcoding() throws Exception {
        Path root = DataAgentQuickStartMain.resolveProjectRoot();
        List<String> forbiddenDomainWords = List.of("ecommerce", "subscriptions", "order_amount", "monthly_usd");
        for (String module : List.of("data-agent-spi", "data-agent-core", "data-agent-runtime")) {
            Path srcDir = root.resolve(module).resolve("src/main/java");
            try (Stream<Path> files = Files.walk(srcDir)) {
                List<Path> javaFiles = files.filter(p -> p.toString().endsWith(".java")).toList();
                assertFalse(javaFiles.isEmpty());
                for (Path file : javaFiles) {
                    String content = Files.readString(file, StandardCharsets.UTF_8).toLowerCase();
                    for (String word : forbiddenDomainWords) {
                        assertFalse(content.contains(word),
                                "Core/runtime file " + file + " must not contain domain-specific term: " + word);
                    }
                }
            }
        }
    }
}
