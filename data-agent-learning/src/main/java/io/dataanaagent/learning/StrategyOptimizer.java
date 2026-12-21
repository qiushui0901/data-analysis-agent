package io.dataanaagent.learning;

import io.dataanaagent.learning.model.Experience;

import java.util.List;

/**
 * Extension SPI reserved for L3/L4 automated prompt, routing, or strategy optimization
 * gated by {@link BenchmarkRunner.RegressionComparison}.
 */
public interface StrategyOptimizer {

    record OptimizationProposal(
            String proposalId,
            String targetComponent,
            String description,
            String patchPayload
    ) {}

    List<OptimizationProposal> propose(List<Experience> verifiedExperiences,
                                       BenchmarkRunner.BenchmarkSummary latestBenchmark);
}
