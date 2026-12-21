package io.dataanaagent.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Standalone CLI entry point to execute the 100-case Agent Benchmark suite and write JSON/console baseline output.
 */
public final class BenchmarkCliMain {
    public static void main(String[] args) throws Exception {
        String suite = args.length > 0 && !args[0].isBlank() ? args[0] : "DataAnaAgent-100-Baseline";
        Path outputPath = args.length > 1 ? Path.of(args[1]) : Path.of("target/benchmark-baseline.json");

        BenchmarkSuiteService.BenchmarkRunView result = BenchmarkSuiteService.runStandaloneSuite(suite);
        var m = result.metrics();

        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .enable(SerializationFeature.INDENT_OUTPUT);
        if (outputPath.getParent() != null) {
            Files.createDirectories(outputPath.getParent());
        }
        mapper.writeValue(outputPath.toFile(), result);

        System.out.println("=== DataAnaAgent Benchmark Baseline (" + result.suiteName() + ") ===");
        System.out.printf("Total Cases: %d | Passed: %d (%.2f%%)%n", m.totalCases(), m.passedCases(), m.overallPassRate());
        System.out.printf("Basic Query Accuracy: %.2f%% | SQL Execution Success: %.2f%%%n",
                m.basicQueryAccuracy(), m.sqlExecutionSuccessRate());
        System.out.printf("Multi-Turn Context Accuracy: %.2f%% | Evidence Coverage: %.2f%%%n",
                m.multiTurnContextAccuracy(), m.evidenceCoverageRate());
        System.out.printf("Permission Violations: %d | Unsupported Key Conclusions: %d%n",
                m.permissionViolations(), m.unsupportedKeyConclusions());
        System.out.printf("Avg Latency: %.2f ms | Avg Tokens: %.1f | Total Est Cost: $%s | Avg Tools: %.2f | Dup Queries: %d%n",
                m.avgLatencyMs(), m.avgTokens(), m.totalEstimatedCostUsd(), m.avgToolCalls(), m.duplicateQueryCount());
        System.out.println("--- Category Breakdown ---");
        for (var cat : m.byCategory()) {
            System.out.printf("  %-20s (%s): %d/%d (%.2f%%) avg %.2f ms%n",
                    cat.category(), cat.categoryLabel(), cat.passed(), cat.total(), cat.passRate(), cat.avgLatencyMs());
        }
        System.out.println("Report written to: " + outputPath.toAbsolutePath());
    }
}
