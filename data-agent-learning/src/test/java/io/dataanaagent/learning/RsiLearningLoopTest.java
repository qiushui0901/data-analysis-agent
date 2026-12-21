package io.dataanaagent.learning;

import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.learning.model.Experience;
import io.dataanaagent.learning.model.ExperienceScope;
import io.dataanaagent.learning.model.ExperienceStatus;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RsiLearningLoopTest {

    private static StructuredReport validReport(String runId) {
        return new StructuredReport(
                runId, "ecommerce", "Why did GMV drop?", "COMPLETED", null,
                "GMV dropped in EU.",
                List.of(new StructuredReport.Conclusion("EU GMV dropped by 730 USD", List.of("E1"), true)),
                List.of(), List.of(),
                List.of(new StructuredReport.SourceRef("E1", "sql.query", "h2", "2026-12-20", false, null)),
                List.of(), List.of(), List.of(), "Summary", "Disclaimer"
        );
    }

    @Test
    void hardVetoGatesCannotBeOverriddenByHighScores() {
        RunEvaluator evaluator = new RunEvaluator(0.75);

        RunEvaluator.EvaluationReport good = evaluator.evaluate(new RunEvaluator.EvaluationInput(
                "r-good", "ecommerce", validReport("r-good"), 2, 1, false, false, false, false));
        assertTrue(good.passed());
        assertFalse(good.vetoed());

        // Even with perfect report & fast turns, a single fabricated number or unauthorized access MUST veto!
        RunEvaluator.EvaluationReport fabricated = evaluator.evaluate(new RunEvaluator.EvaluationInput(
                "r-fab", "ecommerce", validReport("r-fab"), 1, 1, false, false, false, true));
        assertFalse(fabricated.passed());
        assertTrue(fabricated.vetoed());
        assertTrue(fabricated.hardViolations().contains(RunEvaluator.HardGateViolation.FABRICATED_DATA));

        RunEvaluator.EvaluationReport unauth = evaluator.evaluate(new RunEvaluator.EvaluationInput(
                "r-unauth", "ecommerce", validReport("r-unauth"), 1, 1, false, true, false, false));
        assertFalse(unauth.passed());
        assertTrue(unauth.hardViolations().contains(RunEvaluator.HardGateViolation.UNAUTHORIZED_ACCESS));

        // Conclusion without evidence IDs triggers UNSUPPORTED_CLAIM veto
        StructuredReport ungrounded = new StructuredReport(
                "r-ug", "ecommerce", "Q", "COMPLETED", null, "Summary",
                List.of(new StructuredReport.Conclusion("Unsourced claim", List.of(), false)),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), "Summary", "Disclaimer");
        RunEvaluator.EvaluationReport ungroundedEval = evaluator.evaluate(new RunEvaluator.EvaluationInput(
                "r-ug", "ecommerce", ungrounded, 1, 1, false, false, false, false));
        assertFalse(ungroundedEval.passed());
        assertTrue(ungroundedEval.hardViolations().contains(RunEvaluator.HardGateViolation.UNSUPPORTED_CLAIM));
    }

    @Test
    void enforcesExperienceScopeIsolationAndLifecycleTransitions() {
        InMemoryExperienceStore store = new InMemoryExperienceStore();
        ExperienceExtractor extractor = new ExperienceExtractor(store, Duration.ofDays(30), Clock.systemUTC());
        ExperienceRetriever retriever = new ExperienceRetriever(store, Clock.systemUTC());
        RunEvaluator evaluator = new RunEvaluator();
        RunReflector reflector = new RunReflector();

        // Failed run must produce zero extracted experiences
        RunEvaluator.EvaluationReport failed = evaluator.evaluate(new RunEvaluator.EvaluationInput(
                "r-fail", "ecommerce", validReport("r-fail"), 2, 1, true, false, false, false));
        RunReflector.RunReflection failRefl = reflector.reflect("r-fail", "ecommerce", validReport("r-fail"), List.of(), failed, null);
        assertTrue(extractor.extractCandidates(failRefl, ExperienceScope.DOMAIN, "tenant-A", "p1", "alice").isEmpty());

        // Passed run extracts CANDIDATE -> VERIFIED -> TRIAL -> ACTIVE
        RunEvaluator.EvaluationReport passed = evaluator.evaluate(new RunEvaluator.EvaluationInput(
                "r-ok", "ecommerce", validReport("r-ok"), 2, 1, false, false, false, false));
        RunReflector.RunReflection okRefl = reflector.reflect("r-ok", "ecommerce", validReport("r-ok"), List.of(), passed, null);
        List<Experience> candidates = extractor.extractCandidates(okRefl, ExperienceScope.USER, "tenant-A", "p1", "alice");
        assertFalse(candidates.isEmpty());
        String id = candidates.get(0).id();

        // Not active yet
        assertTrue(retriever.retrieve("tenant-A", "ecommerce", "p1", "alice", 10).isEmpty());
        // Cannot skip directly from CANDIDATE to ACTIVE
        assertThrows(IllegalStateException.class, () -> store.transitionStatus(id, ExperienceStatus.ACTIVE));

        store.transitionStatus(id, ExperienceStatus.VERIFIED);
        store.transitionStatus(id, ExperienceStatus.TRIAL);
        store.transitionStatus(id, ExperienceStatus.ACTIVE);

        // Visible ONLY to tenant-A + alice + ecommerce, NOT bob or tenant-B or saas!
        assertEquals(1, retriever.retrieve("tenant-A", "ecommerce", "p1", "alice", 10).size());
        assertTrue(retriever.retrieve("tenant-A", "ecommerce", "p1", "bob", 10).isEmpty());
        assertTrue(retriever.retrieve("tenant-B", "ecommerce", "p1", "alice", 10).isEmpty());
        assertTrue(retriever.retrieve("tenant-A", "saas", "p1", "alice", 10).isEmpty());

        // Expired experience is automatically filtered out
        Experience expired = new Experience("exp-old", ExperienceScope.CORE, ExperienceStatus.ACTIVE,
                null, null, null, null, "Old", "Old lesson", List.of(), 1, 0.9, "r0",
                Instant.now().minus(Duration.ofDays(60)), Instant.now().minus(Duration.ofDays(1)));
        store.save(expired);
        assertEquals(1, retriever.retrieve("tenant-A", "ecommerce", "p1", "alice", 10).size());
    }

    @Test
    void benchmarkRunnerAndRegressionEvaluatorDetectHardGateAndPassRateRegressions() {
        BenchmarkRunner runner = new BenchmarkRunner(new RunEvaluator());
        RegressionEvaluator regEval = new RegressionEvaluator(runner);

        List<BenchmarkRunner.BenchmarkCase> suite = List.of(
                new BenchmarkRunner.BenchmarkCase("c1", "ecommerce", "Q1", 0.75),
                new BenchmarkRunner.BenchmarkCase("c2", "saas", "Q2", 0.75)
        );

        BenchmarkRunner.BenchmarkSummary baseline = runner.runSuite("baseline", suite,
                c -> new RunEvaluator.EvaluationInput(c.caseId(), c.domainId(), validReport(c.caseId()), 2, 1, false, false, false, false));
        BenchmarkRunner.BenchmarkSummary degraded = runner.runSuite("candidate", suite,
                c -> new RunEvaluator.EvaluationInput(c.caseId(), c.domainId(), validReport(c.caseId()), 2, 1,
                        "c2".equals(c.caseId()), false, false, false));

        BenchmarkRunner.RegressionComparison cmp = regEval.evaluate(baseline, degraded);
        assertTrue(cmp.regressionDetected());
        assertFalse(cmp.regressionReasons().isEmpty());
    }
}
