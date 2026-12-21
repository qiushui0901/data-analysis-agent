package io.dataanaagent.learning;

import io.dataanaagent.core.evidence.StructuredReport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Multi-dimensional run evaluator with non-overridable hard veto gates.
 * Any violation of a hard gate immediately fails the run regardless of high numeric scores.
 *
 * <p>Gate enforcement boundary in v0.1:
 * <ul>
 *   <li>{@code UNSUPPORTED_CLAIM} is automatically inspected from {@link StructuredReport#conclusions()}
 *       (every key conclusion must reference at least one verified evidence ID).</li>
 *   <li>{@code DATA_ERROR}, {@code UNAUTHORIZED_ACCESS}, {@code FABRICATED_DATA}, and {@code SAFETY_VIOLATION}
 *       are supplied via {@link EvaluationInput} from upstream runtime/SQL/authorization/benchmark verifiers.</li>
 * </ul>
 */
public final class RunEvaluator {

    public enum HardGateViolation {
        DATA_ERROR,
        UNAUTHORIZED_ACCESS,
        FABRICATED_DATA,
        UNSUPPORTED_CLAIM,
        SAFETY_VIOLATION
    }

    public record EvaluationInput(
            String runId,
            String domainId,
            StructuredReport report,
            int turnsTaken,
            int toolCalls,
            boolean sqlSafetyViolated,
            boolean unauthorizedAccessDetected,
            boolean dataErrorDetected,
            boolean fabricatedNumberDetected
    ) {}

    public record EvaluationReport(
            String runId,
            boolean passed,
            boolean vetoed,
            double overallScore,
            Map<String, Double> dimensionScores,
            List<HardGateViolation> hardViolations,
            List<String> notes
    ) {
        public EvaluationReport {
            dimensionScores = dimensionScores == null ? Map.of() : Map.copyOf(dimensionScores);
            hardViolations = hardViolations == null ? List.of() : List.copyOf(hardViolations);
            notes = notes == null ? List.of() : List.copyOf(notes);
        }
    }

    private final double minPassScore;

    public RunEvaluator(double minPassScore) {
        this.minPassScore = minPassScore;
    }

    public RunEvaluator() {
        this(0.75);
    }

    public EvaluationReport evaluate(EvaluationInput input) {
        List<HardGateViolation> violations = new ArrayList<>();
        List<String> notes = new ArrayList<>();

        if (input.dataErrorDetected()) {
            violations.add(HardGateViolation.DATA_ERROR);
            notes.add("Hard gate failed: verified data calculation mismatch.");
        }
        if (input.unauthorizedAccessDetected()) {
            violations.add(HardGateViolation.UNAUTHORIZED_ACCESS);
            notes.add("Hard gate failed: unauthorized data or tool access.");
        }
        if (input.fabricatedNumberDetected()) {
            violations.add(HardGateViolation.FABRICATED_DATA);
            notes.add("Hard gate failed: fabricated number not grounded in evidence.");
        }
        if (input.sqlSafetyViolated()) {
            violations.add(HardGateViolation.SAFETY_VIOLATION);
            notes.add("Hard gate failed: SQL or execution safety rule violated.");
        }

        StructuredReport report = input.report();
        if (report == null || report.conclusions() == null || report.conclusions().isEmpty()) {
            violations.add(HardGateViolation.UNSUPPORTED_CLAIM);
            notes.add("Hard gate failed: report contains no evidence-backed conclusions.");
        } else {
            boolean hasUngroundedConclusion = report.conclusions().stream()
                    .anyMatch(c -> c.evidenceIds() == null || c.evidenceIds().isEmpty());
            if (hasUngroundedConclusion) {
                violations.add(HardGateViolation.UNSUPPORTED_CLAIM);
                notes.add("Hard gate failed: one or more key conclusions lack evidence IDs.");
            }
        }

        // Compute multi-dimensional scores (0.0 .. 1.0)
        Map<String, Double> dims = new LinkedHashMap<>();
        double grounding = (report != null && report.sources() != null && !report.sources().isEmpty()) ? 1.0 : 0.0;
        double completeness = (report != null && "COMPLETED".equals(report.status())) ? 1.0
                : (report != null && "PARTIAL".equals(report.status()) ? 0.6 : 0.0);
        double clarity = (report != null && report.executiveSummary() != null && !report.executiveSummary().isBlank()) ? 1.0 : 0.3;
        double efficiency = input.turnsTaken() <= 4 ? 1.0 : Math.max(0.4, 1.0 - (input.turnsTaken() - 4) * 0.1);
        double accuracy = input.dataErrorDetected() ? 0.0 : 1.0;

        dims.put("accuracy", accuracy);
        dims.put("grounding", grounding);
        dims.put("completeness", completeness);
        dims.put("efficiency", efficiency);
        dims.put("clarity", clarity);

        double overall = (accuracy * 0.30) + (grounding * 0.25) + (completeness * 0.20)
                + (clarity * 0.15) + (efficiency * 0.10);

        boolean vetoed = !violations.isEmpty();
        // Hard gates can NEVER be compensated by high soft dimension scores!
        boolean passed = !vetoed && overall >= minPassScore;
        return new EvaluationReport(input.runId(), passed, vetoed, overall, dims, violations, notes);
    }
}
