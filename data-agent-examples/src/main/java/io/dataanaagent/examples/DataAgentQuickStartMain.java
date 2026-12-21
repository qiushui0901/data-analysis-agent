package io.dataanaagent.examples;

import io.dataanaagent.core.evidence.ResultReviewer;
import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.core.explore.AutonomousExplorer;
import io.dataanaagent.core.explore.ExplorationPlanner;
import io.dataanaagent.core.model.ModelRegistry;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.core.model.RoutingPolicy;
import io.dataanaagent.core.model.UsageMonitor;
import io.dataanaagent.core.prompt.PromptAssembler;
import io.dataanaagent.core.sql.ControlledSqlExecutor;
import io.dataanaagent.core.sql.SqlSafetyValidator;
import io.dataanaagent.learning.ExperienceExtractor;
import io.dataanaagent.learning.ExperienceRetriever;
import io.dataanaagent.learning.InMemoryExperienceStore;
import io.dataanaagent.learning.RunEvaluator;
import io.dataanaagent.learning.RunReflector;
import io.dataanaagent.learning.model.Experience;
import io.dataanaagent.learning.model.ExperienceScope;
import io.dataanaagent.learning.model.ExperienceStatus;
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

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Zero-key, zero-external-database offline QuickStart demonstrating:
 * 1) Loading CSV tables automatically into embedded H2;
 * 2) Running autonomous analysis on the E-Commerce domain (GMV attribution + payment check);
 * 3) Running RSI evaluation, reflection, and scoped experience promotion;
 * 4) Switching to the SaaS domain on the EXACT SAME core + runtime instance with zero code changes!
 */
public final class DataAgentQuickStartMain {

    public static void main(String[] args) throws Exception {
        Path root = resolveProjectRoot();
        System.out.println("=== DataAnaAgent v0.1 Offline QuickStart ===");
        System.out.println("Project root: " + root.toAbsolutePath());

        // 1. Load two completely independent declarative domains from YAML + CSV
        SemanticModel ecomModel = YamlSemanticLoader.loadFromDirectory(root.resolve("examples/ecommerce"));
        SemanticModel saasModel = YamlSemanticLoader.loadFromDirectory(root.resolve("examples/saas"));

        DataSource ecomDs = CsvH2TableLoader.loadDirectory(root.resolve("examples/ecommerce/data"));
        DataSource saasDs = CsvH2TableLoader.loadDirectory(root.resolve("examples/saas/data"));

        SqlSafetyValidator validator = new SqlSafetyValidator();
        DomainRoutedSqlTool sqlTool = new DomainRoutedSqlTool(validator)
                .registerDomainDataSource("ecommerce", ecomDs)
                .registerDomainDataSource("saas", saasDs);

        // 2. Configure two independent mock models (planner + cross-model reviewer)
        MockModelProvider plannerProvider = DemoModels.planner();
        MockModelProvider reviewerProvider = DemoModels.reviewer();

        RoutingPolicy policy = RoutingPolicy.builder("quickstart-v1")
                .route(ModelTaskType.PLAN, List.of("planner", "reviewer"))
                .route(ModelTaskType.REPLAN, List.of("planner", "reviewer"))
                .route(ModelTaskType.ROOT_CAUSE_ANALYSIS, List.of("planner", "reviewer"))
                .route(ModelTaskType.SQL_REPAIR, List.of("reviewer", "planner"))
                .route(ModelTaskType.VERIFY, List.of("reviewer", "planner"))
                .build();

        ModelRegistry registry = new ModelRegistry(policy);
        registry.register(new ModelCapabilities(
                "planner", "mock-planner-v1", 32768, 4096, true, true,
                Set.of("low", "medium", "high"), Set.of(DataClass.SYNTHETIC, DataClass.AGGREGATE),
                4, 30_000, new BigDecimal("1.0"), new BigDecimal("3.0"), null), plannerProvider);
        registry.register(new ModelCapabilities(
                "reviewer", "mock-reviewer-v1", 32768, 4096, true, true,
                Set.of("low", "medium", "high"), Set.of(DataClass.SYNTHETIC, DataClass.AGGREGATE),
                4, 30_000, new BigDecimal("0.8"), new BigDecimal("2.4"), null), reviewerProvider);

        UsageMonitor usageMonitor = new UsageMonitor();
        ModelRouter router = new ModelRouter(registry, usageMonitor);
        PromptAssembler prompts = new PromptAssembler(root.resolve("prompts"), "core-v0.1");

        // 3. Wire RSI learning store + runtime + autonomous explorer
        InMemoryExperienceStore experienceStore = new InMemoryExperienceStore();
        ExperienceRetriever retriever = new ExperienceRetriever(experienceStore, Clock.systemUTC());
        ExperienceExtractor extractor = new ExperienceExtractor(experienceStore, Duration.ofDays(30), Clock.systemUTC());
        RunEvaluator evaluator = new RunEvaluator();
        RunReflector reflector = new RunReflector();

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
                ctx -> retriever.retrieveAsPromptLines(ctx.tenantId(), ctx.domainId(), ctx.domainId(), ctx.ownerId(), 5),
                router.policyVersion(), Clock.systemUTC()
        )) {
            // --- Run 1: E-Commerce Domain ---
            RunRecord ecomRun = runtime.createRun(new AgentRuntime.CreateRunRequest(
                    "demo-tenant", "analyst-1", "sess-1", "ecommerce",
                    "Why did GMV drop on 2026-12-20 compared to 2026-12-19?",
                    "standard", "req-ecom-1", null, Map.of(), false
            ));
            ecomRun = runtime.runToTerminalOrWait(ecomRun.runId(), "quickstart-worker", 10);
            StructuredReport ecomReport = runtime.extractReport(ecomRun);

            System.out.println("\n--- [Domain 1: E-Commerce] State=" + ecomRun.state() + " ---");
            System.out.println(ecomReport.rawFallbackText());

            // --- RSI Loop on E-Commerce Run ---
            RunEvaluator.EvaluationReport eval = evaluator.evaluate(new RunEvaluator.EvaluationInput(
                    ecomRun.runId(), "ecommerce", ecomReport, 3, 2, false, false, false, false));
            RunReflector.RunReflection reflection = reflector.reflect(
                    ecomRun.runId(), "ecommerce", ecomReport, List.of(), eval, "Accurate regional attribution.");
            List<Experience> extracted = extractor.extractCandidates(
                    reflection, ExperienceScope.DOMAIN, "demo-tenant", "ecommerce", "analyst-1");
            for (Experience exp : extracted) {
                experienceStore.transitionStatus(exp.id(), ExperienceStatus.VERIFIED);
                experienceStore.transitionStatus(exp.id(), ExperienceStatus.ACTIVE);
            }
            System.out.println("\n[RSI] Evaluation passed=" + eval.passed()
                    + " score=" + String.format("%.2f", eval.overallScore())
                    + " promotedExperiences=" + extracted.size());

            // --- Run 2: Switch to SaaS Domain on the EXACT SAME Runtime ---
            RunRecord saasRun = runtime.createRun(new AgentRuntime.CreateRunRequest(
                    "demo-tenant", "analyst-1", "sess-1", "saas",
                    "Why did active MRR decline between 2026-11-30 and 2026-12-20?",
                    "standard", "req-saas-1", null, Map.of(), false
            ));
            saasRun = runtime.runToTerminalOrWait(saasRun.runId(), "quickstart-worker", 10);
            StructuredReport saasReport = runtime.extractReport(saasRun);

            System.out.println("\n--- [Domain 2: SaaS] State=" + saasRun.state() + " ---");
            System.out.println(saasReport.rawFallbackText());

            System.out.println("\n--- Usage Monitor Summary ---");
            UsageMonitor.UsageSummary summary = usageMonitor.summary();
            System.out.println("Total model calls: " + summary.total().calls()
                    + ", models used: " + summary.byModel().keySet()
                    + ", knownCostUsd: $" + summary.total().totalCostUsd());
        } finally {
            stream.close();
            usageMonitor.close();
        }
    }

    public static Path resolveProjectRoot() {
        Path cwd = Path.of("").toAbsolutePath();
        if (Files.isDirectory(cwd.resolve("examples"))) {
            return cwd;
        }
        if (cwd.getParent() != null && Files.isDirectory(cwd.getParent().resolve("examples"))) {
            return cwd.getParent();
        }
        return cwd;
    }
}
