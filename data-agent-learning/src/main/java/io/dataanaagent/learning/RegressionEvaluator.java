package io.dataanaagent.learning;

/**
 * Dedicated regression evaluator comparing a candidate benchmark run against a baseline
 * to enforce zero hard-gate regressions before promoting experiences or strategies.
 */
public final class RegressionEvaluator {

    private final BenchmarkRunner runner;

    public RegressionEvaluator(BenchmarkRunner runner) {
        this.runner = runner == null ? new BenchmarkRunner(new RunEvaluator()) : runner;
    }

    public RegressionEvaluator() {
        this(new BenchmarkRunner(new RunEvaluator()));
    }

    public BenchmarkRunner.RegressionComparison evaluate(BenchmarkRunner.BenchmarkSummary baseline,
                                                         BenchmarkRunner.BenchmarkSummary candidate) {
        return runner.compare(baseline, candidate);
    }
}
