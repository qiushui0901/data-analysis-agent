package io.dataanaagent.learning;

import io.dataanaagent.core.evidence.StructuredReport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Produces a structured post-run reflection from execution trace, evaluation outcome, and optional human feedback.
 */
public final class RunReflector {

    public record RunReflection(
            String runId,
            String domainId,
            boolean eligibleForExtraction,
            String summary,
            List<String> whatWorked,
            List<String> improvements,
            List<String> candidateLessons,
            Instant reflectedAt
    ) {
        public RunReflection {
            whatWorked = whatWorked == null ? List.of() : List.copyOf(whatWorked);
            improvements = improvements == null ? List.of() : List.copyOf(improvements);
            candidateLessons = candidateLessons == null ? List.of() : List.copyOf(candidateLessons);
        }
    }

    public RunReflection reflect(String runId,
                                 String domainId,
                                 StructuredReport report,
                                 List<String> executionTrace,
                                 RunEvaluator.EvaluationReport evaluation,
                                 String userFeedback) {
        List<String> worked = new ArrayList<>();
        List<String> improvements = new ArrayList<>();
        List<String> lessons = new ArrayList<>();

        if (evaluation.passed()) {
            worked.add("All hard safety and grounding gates passed with score "
                    + String.format("%.2f", evaluation.overallScore()));
            if (report != null && report.sources() != null && !report.sources().isEmpty()) {
                String tools = report.sources().stream()
                        .map(StructuredReport.SourceRef::toolName)
                        .distinct()
                        .reduce((a, b) -> a + ", " + b).orElse("");
                worked.add("Grounded report using verified tools: " + tools);
                lessons.add("For domain '" + domainId + "', verified analytical pattern using [" + tools
                        + "] achieved evidence-backed conclusion.");
            }
        } else {
            for (RunEvaluator.HardGateViolation v : evaluation.hardViolations()) {
                improvements.add("Eliminate hard gate violation: " + v.name());
            }
            if (evaluation.notes() != null) {
                improvements.addAll(evaluation.notes());
            }
        }

        if (executionTrace != null && executionTrace.stream().anyMatch(t -> t.startsWith("SQL_REPAIRED"))) {
            improvements.add("Initial SQL required repair; tighten schema prompt hints.");
            if (evaluation.passed()) {
                lessons.add("Always include explicit date partition filter and LIMIT on first SQL attempt.");
            }
        }

        if (userFeedback != null && !userFeedback.isBlank()) {
            improvements.add("User feedback noted: " + userFeedback.trim());
        }

        String summary = evaluation.passed()
                ? "Run " + runId + " succeeded cleanly and is eligible for experience extraction."
                : "Run " + runId + " failed evaluation (vetoed=" + evaluation.vetoed() + "); experience extraction blocked.";

        return new RunReflection(
                runId, domainId, evaluation.passed(), summary,
                worked, improvements, evaluation.passed() ? lessons : List.of(),
                Instant.now()
        );
    }
}
