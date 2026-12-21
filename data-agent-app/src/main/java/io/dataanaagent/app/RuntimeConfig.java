package io.dataanaagent.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.core.evidence.ResultReviewer;
import io.dataanaagent.core.explore.*;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.core.prompt.PromptAssembler;
import io.dataanaagent.core.sql.*;
import io.dataanaagent.learning.*;
import io.dataanaagent.learning.model.ExperienceScope;
import io.dataanaagent.plugins.storage.jdbc.JdbcRunRepository;

import io.dataanaagent.runtime.coordinator.*;
import io.dataanaagent.runtime.session.ConversationManager;
import io.dataanaagent.runtime.stream.EventStreamService;
import io.dataanaagent.spi.domain.DomainProvider;
import io.dataanaagent.spi.security.AuthorizationProvider;
import io.dataanaagent.spi.storage.*;
import io.dataanaagent.spi.tool.AgentTool;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods = false)
class RuntimeConfig {
    @Bean Clock clock() { return Clock.systemUTC(); }

    @Bean @DependsOnDatabaseInitialization
    JdbcRunRepository repository(DataSource ds, Clock clock) { return new JdbcRunRepository(ds, clock); }

    @Bean EventStreamService events(RunRepository repo) { return new EventStreamService(repo); }
    @Bean ConversationManager conversations(SessionStore sessions) { return new ConversationManager(sessions); }
    @Bean ExperienceRetriever retriever(ExperienceStore store, Clock clock) {
        return new ExperienceRetriever(store, clock);
    }
    @Bean ExperienceExtractor extractor(ExperienceStore store, Clock clock) {
        return new ExperienceExtractor(store, Duration.ofDays(30), clock);
    }
    @Bean RunEvaluator evaluator() { return new RunEvaluator(); }
    @Bean RunReflector reflector() { return new RunReflector(); }
    @Bean PromptAssembler prompts(AgentSettings settings) {
        return new PromptAssembler(settings.directory().resolve("prompts"), "core-v0.1");
    }
    @Bean ExplorationPlanner planner(ModelRouter router, PromptAssembler prompts) {
        return new ExplorationPlanner(router, prompts);
    }
    @Bean ControlledSqlExecutor executor(SqlSafetyValidator validator, ModelRouter router, PromptAssembler prompts) {
        return new ControlledSqlExecutor(validator, router, prompts);
    }
    @Bean ResultReviewer reviewer(ModelRouter router, PromptAssembler prompts) {
        return new ResultReviewer(router, prompts);
    }

    record Catalog(Map<String, DomainProvider> domains, Map<String, AgentTool> tools) {}

    @Bean Catalog catalog(List<DomainProvider> domains, List<AgentTool> tools) {
        return new Catalog(domains.stream().collect(Collectors.toUnmodifiableMap(DomainProvider::domainId, Function.identity())),
                tools.stream().collect(Collectors.toUnmodifiableMap(t -> t.definition().name(), Function.identity())));
    }

    @Bean AutonomousExplorer explorer(ExplorationPlanner planner, ControlledSqlExecutor sql,
                                     ResultReviewer reviewer, Catalog catalog, AuthorizationProvider auth, Clock clock) {
        return new AutonomousExplorer(planner, sql, reviewer, catalog.tools(), auth, clock);
    }

    @Bean AgentRuntime runtime(RunRepository repo, AutonomousExplorer explorer, Catalog catalog,
                               AuthorizationProvider auth, ConversationManager conversations, EventStreamService events,
                               ExperienceRetriever retriever, ModelRouter router, AgentSettings settings, Clock clock) {
        if (settings.lease().compareTo(Duration.ofSeconds(3)) < 0) throw new IllegalArgumentException("Lease too short");
        return new AgentRuntime(repo, explorer, catalog.domains(), catalog.tools(), auth, conversations, events,
                settings.lease(), ctx -> retriever.retrieveAsPromptLines(ctx.tenantId(), ctx.domainId(),
                ctx.domainId(), ctx.ownerId(), 5), router.policyVersion(), clock);
    }

    // AgentRuntime owns scheduler shutdown. Keep the lease heartbeat alive while workers drain.
    @Bean(initMethod = "start", destroyMethod = "")
    RunScheduler scheduler(RunRepository repo, AgentRuntime runtime, AgentSettings settings, Clock clock,
                           MeterRegistry meters, RunEvaluator evaluator, RunReflector reflector,
                           ExperienceExtractor extractor, ObjectMapper mapper) {
        var scheduler = new RunScheduler(repo, (id, worker) -> {
            var result = meters.timer("agent.advance").record(() -> runtime.advanceOnce(id, worker));
            result.filter(r -> r.state().isTerminal()).ifPresent(r -> {
                meters.counter("agent.finished", "state", r.state().name()).increment();
                if (!"COMPLETED".equals(r.state().name()) || r.resultJson() == null) return;
                try {
                    var report = runtime.extractReport(r);
                    int turns = mapper.readTree(r.stateJson()).path("turns").asInt();
                    var steps = repo.listSteps(id);
                    // A failed tool run or unresolved data gap requires human review.
                    if (!report.dataGaps().isEmpty() || steps.stream().anyMatch(step ->
                            step.state() != StepState.READY && step.state() != StepState.EMPTY)) return;
                    var sources = report.sources().stream().map(source -> source.evidenceId()).collect(Collectors.toSet());
                    boolean missingEvidence = report.conclusions().stream().anyMatch(c ->
                            c.evidenceIds() == null || !sources.containsAll(c.evidenceIds()));
                    var evaluation = evaluator.evaluate(new RunEvaluator.EvaluationInput(id, r.domainId(), report,
                            turns, steps.size(), false, false, missingEvidence, false));
                    if (evaluation.passed()) {
                        var reflection = reflector.reflect(id, r.domainId(), report, List.of(), evaluation, "");
                        extractor.extractCandidates(reflection, ExperienceScope.USER, r.tenantId(), r.domainId(), r.ownerId());
                    }
                } catch (Exception error) {
                    meters.counter("agent.learning.errors").increment();
                    org.slf4j.LoggerFactory.getLogger(RuntimeConfig.class).warn("Learning failed for {}", id, error);
                }
            });
        }, null, settings.workers(), settings.pollMs(), clock);
        runtime.attachScheduler(scheduler);
        return scheduler;
    }
}
