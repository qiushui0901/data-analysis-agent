package io.dataanaagent.spi.domain;

import java.util.List;

/**
 * Reusable domain analysis playbook (e.g., revenue drop attribution, churn investigation).
 */
public record AnalysisStrategy(
        String id,
        String name,
        String description,
        List<String> triggerKeywords,
        List<String> recommendedSteps,
        List<String> requiredMetrics
) {
    public AnalysisStrategy {
        triggerKeywords = triggerKeywords == null ? List.of() : List.copyOf(triggerKeywords);
        recommendedSteps = recommendedSteps == null ? List.of() : List.copyOf(recommendedSteps);
        requiredMetrics = requiredMetrics == null ? List.of() : List.copyOf(requiredMetrics);
    }
}
