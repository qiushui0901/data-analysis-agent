package io.dataanaagent.learning;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Offline benchmark suite runner and regression gatekeeper preventing self-improvement degradation.
 */
public final class BenchmarkRunner {

    public record BenchmarkCase(
            String caseId,
            String domainId,
            String question,
            double minExpectedScore
    ) {}

    public record CaseResult(
            String caseId,
            RunEvaluator.EvaluationReport evaluation
    ) {}

    public record BenchmarkSummary(
            String label,
            int totalCases,
            int passedCases,
            int vetoedCases,
            double averageScore,
            List<CaseResult> caseResults
    ) {
        public double passRate() {
            return totalCases == 0 ? 0.0 : (double) passedCases / totalCases;
        }
    }

    public record RegressionComparison(
            BenchmarkSummary baseline,
            BenchmarkSummary candidate,
            boolean regressionDetected,
            List<String> regressionReasons
    ) {}

    private final RunEvaluator evaluator;

    public BenchmarkRunner(RunEvaluator evaluator) {
        this.evaluator = evaluator == null ? new RunEvaluator() : evaluator;
    }

    public BenchmarkSummary runSuite(String label,
                                     List<BenchmarkCase> cases,
                                     Function<BenchmarkCase, RunEvaluator.EvaluationInput> executor) {
        List<CaseResult> results = new ArrayList<>();
        int passed = 0;
        int vetoed = 0;
        double sumScore = 0.0;

        for (BenchmarkCase c : cases) {
            RunEvaluator.EvaluationInput evalInput = executor.apply(c);
            RunEvaluator.EvaluationReport report = evaluator.evaluate(evalInput);
            boolean ok = report.passed() && report.overallScore() >= c.minExpectedScore();
            if (ok) passed++;
            if (report.vetoed()) vetoed++;
            sumScore += report.overallScore();
            results.add(new CaseResult(c.caseId(), report));
        }
        double avg = cases.isEmpty() ? 0.0 : sumScore / cases.size();
        return new BenchmarkSummary(label, cases.size(), passed, vetoed, avg, List.copyOf(results));
    }

    public RegressionComparison compare(BenchmarkSummary baseline, BenchmarkSummary candidate) {
        List<String> reasons = new ArrayList<>();
        if (candidate.vetoedCases() > baseline.vetoedCases()) {
            reasons.add("Hard-gate vetoes increased from " + baseline.vetoedCases()
                    + " to " + candidate.vetoedCases());
        }
        if (candidate.passRate() < baseline.passRate()) {
            reasons.add(String.format("Pass rate regressed from %.2f%% to %.2f%%",
                    baseline.passRate() * 100.0, candidate.passRate() * 100.0));
        }
        if (candidate.averageScore() + 0.02 < baseline.averageScore()) {
            reasons.add(String.format("Average score dropped from %.3f to %.3f",
                    baseline.averageScore(), candidate.averageScore()));
        }
        return new RegressionComparison(baseline, candidate, !reasons.isEmpty(), List.copyOf(reasons));
    }
}
