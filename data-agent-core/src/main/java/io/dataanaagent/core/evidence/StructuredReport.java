package io.dataanaagent.core.evidence;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import java.util.Map;

/**
 * Conclusion-first structured analysis report with full evidence provenance,
 * explicit assumptions, chart specifications, recommendations, and plain-text fallback.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StructuredReport(
        String runId,
        String domainId,
        String question,
        String status,
        String stopReason,
        String executiveSummary,
        List<Conclusion> conclusions,
        List<String> assumptions,
        List<String> dataGaps,
        List<SourceRef> sources,
        List<KpiCard> kpis,
        List<ChartSpec> chartSpecs,
        List<EvidenceCard> evidenceCards,
        String rawFallbackText,
        String disclaimer,
        List<String> recommendations
) {
    public StructuredReport {
        recommendations = recommendations == null ? List.of() : List.copyOf(recommendations);
    }

    public StructuredReport(
            String runId,
            String domainId,
            String question,
            String status,
            String stopReason,
            String executiveSummary,
            List<Conclusion> conclusions,
            List<String> assumptions,
            List<String> dataGaps,
            List<SourceRef> sources,
            List<KpiCard> kpis,
            List<ChartSpec> chartSpecs,
            List<EvidenceCard> evidenceCards,
            String rawFallbackText,
            String disclaimer
    ) {
        this(runId, domainId, question, status, stopReason, executiveSummary, conclusions,
                assumptions, dataGaps, sources, kpis, chartSpecs, evidenceCards,
                rawFallbackText, disclaimer, List.of());
    }

    public record Conclusion(String statement, List<String> evidenceIds, boolean verified) {}
    public record SourceRef(String evidenceId, String toolName, String engine, String dateRange, boolean reused, String reusedFromRunId) {}
    public record KpiCard(String label, String value, String evidenceId) {}
    public record ChartSpec(String chartType, String title, String xAxis, String yAxis, String evidenceId, List<Map<String, Object>> series) {}
    public record EvidenceCard(String evidenceId, String title, String toolName, int rowCount, boolean truncated, List<String> columns, List<List<Object>> rows, String sql) {}
}
