package io.dataanaagent.core.evidence;

import io.dataanaagent.spi.tool.TabularData;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds a conclusion-first {@link StructuredReport} from verified {@link EvidenceItem}s
 * and deterministic {@link EvidenceInsights}.
 */
public final class StructuredReportBuilder {

    private static final String DEFAULT_DISCLAIMER =
            "All quantitative values are grounded in server-verified read-only queries. Correlation does not imply causation.";

    private StructuredReportBuilder() {}

    public static StructuredReport build(String runId,
                                         String domainId,
                                         String question,
                                         String status,
                                         String stopReason,
                                         String draftSummary,
                                         List<EvidenceItem> evidence,
                                         List<String> assumptions,
                                         List<String> dataGaps) {
        return build(runId, domainId, question, status, stopReason, draftSummary, evidence, assumptions, dataGaps, List.of());
    }

    public static StructuredReport build(String runId,
                                         String domainId,
                                         String question,
                                         String status,
                                         String stopReason,
                                         String draftSummary,
                                         List<EvidenceItem> evidence,
                                         List<String> assumptions,
                                         List<String> dataGaps,
                                         List<String> recommendations) {
        List<EvidenceItem> items = evidence == null ? List.of() : evidence;
        List<EvidenceInsights.Insight> insights = EvidenceInsights.analyze(items);

        List<StructuredReport.Conclusion> conclusions = new ArrayList<>();
        for (EvidenceInsights.Insight insight : insights) {
            for (String line : insight.statements()) {
                conclusions.add(new StructuredReport.Conclusion(line, List.of(insight.evidenceId()), true));
            }
        }
        if (conclusions.isEmpty() && draftSummary != null && !draftSummary.isBlank()) {
            List<String> allIds = items.stream().map(EvidenceItem::id).toList();
            conclusions.add(new StructuredReport.Conclusion(draftSummary.trim(), allIds, !allIds.isEmpty()));
        }

        List<StructuredReport.SourceRef> sources = new ArrayList<>();
        List<StructuredReport.KpiCard> kpis = new ArrayList<>();
        List<StructuredReport.ChartSpec> charts = new ArrayList<>();
        List<StructuredReport.EvidenceCard> cards = new ArrayList<>();

        for (EvidenceItem item : items) {
            TabularData data = item.data();
            sources.add(new StructuredReport.SourceRef(
                    item.id(),
                    item.toolName(),
                    data == null ? "unknown" : data.engine(),
                    data == null ? "" : data.dateRange(),
                    item.reused(),
                    item.reusedFromRunId()
            ));
            if (data != null) {
                cards.add(new StructuredReport.EvidenceCard(
                        item.id(),
                        item.title(),
                        item.toolName(),
                        data.rowCount(),
                        data.truncated(),
                        data.columns(),
                        data.rows(),
                        data.sql()
                ));
                extractKpisAndCharts(item, data, kpis, charts);
            }
        }

        String executiveSummary;
        if (draftSummary != null && !draftSummary.isBlank()) {
            executiveSummary = draftSummary.trim();
        } else if (!conclusions.isEmpty()) {
            executiveSummary = conclusions.get(0).statement();
        } else {
            executiveSummary = "Analysis finished with status " + status
                    + (stopReason != null ? " (" + stopReason + ")" : "") + ".";
        }

        List<String> effectiveAssumptions = new ArrayList<>();
        if (assumptions != null) effectiveAssumptions.addAll(assumptions);
        if (items.stream().anyMatch(EvidenceItem::reused)) {
            effectiveAssumptions.add("Included verified evidence reused from a previous completed run in the same session.");
        }

        List<String> effectiveGaps = new ArrayList<>();
        if (dataGaps != null) effectiveGaps.addAll(dataGaps);
        if (stopReason != null && !stopReason.isBlank()) {
            effectiveGaps.add("Stop reason: " + stopReason);
        }
        if (items.stream().anyMatch(EvidenceItem::truncated)) {
            effectiveGaps.add("One or more evidence tables hit row-limit truncation.");
        }

        StringBuilder fallback = new StringBuilder();
        fallback.append("# Executive Summary\n").append(executiveSummary).append("\n\n");
        if (!conclusions.isEmpty()) {
            fallback.append("## Key Findings\n");
            for (StructuredReport.Conclusion c : conclusions) {
                fallback.append("- ").append(c.statement())
                        .append(" (sources: ").append(c.evidenceIds()).append(")\n");
            }
            fallback.append('\n');
        }
        if (!effectiveAssumptions.isEmpty()) {
            fallback.append("## Assumptions\n");
            for (String a : effectiveAssumptions) fallback.append("- ").append(a).append('\n');
            fallback.append('\n');
        }
        if (!effectiveGaps.isEmpty()) {
            fallback.append("## Data Gaps\n");
            for (String g : effectiveGaps) fallback.append("- ").append(g).append('\n');
            fallback.append('\n');
        }
        List<String> effectiveRecommendations = new ArrayList<>();
        if (recommendations != null) {
            for (String rec : recommendations) {
                if (rec != null && !rec.isBlank()) effectiveRecommendations.add(rec.trim());
            }
        }
        if (effectiveRecommendations.isEmpty() && !insights.isEmpty()) {
            for (EvidenceInsights.Insight ins : insights) {
                if ("ATTRIBUTION".equals(ins.kind()) && !ins.drivers().isEmpty()) {
                    var top = ins.drivers().get(0);
                    effectiveRecommendations.add("优先核查主要变化维度「" + top.dimensionValue()
                            + "」（变化 " + top.delta().stripTrailingZeros().toPlainString()
                            + "，占比 " + top.contributionSharePct().stripTrailingZeros().toPlainString()
                            + "%），定位业务动作或转化异常原因 [" + ins.evidenceId() + "]。");
                }
            }
        }
        if (!effectiveRecommendations.isEmpty()) {
            fallback.append("## Recommendations\n");
            for (String r : effectiveRecommendations) fallback.append("- ").append(r).append('\n');
            fallback.append('\n');
        }
        fallback.append("Disclaimer: ").append(DEFAULT_DISCLAIMER);

        return new StructuredReport(
                runId,
                domainId,
                question,
                status,
                stopReason,
                executiveSummary,
                conclusions,
                effectiveAssumptions,
                effectiveGaps,
                sources,
                kpis,
                charts,
                cards,
                fallback.toString().trim(),
                DEFAULT_DISCLAIMER,
                effectiveRecommendations
        );
    }

    private static void extractKpisAndCharts(EvidenceItem item,
                                             TabularData data,
                                             List<StructuredReport.KpiCard> kpis,
                                             List<StructuredReport.ChartSpec> charts) {
        List<String> cols = data.columns();
        List<List<Object>> rows = data.rows();
        if (cols.isEmpty() || rows.isEmpty()) return;

        if (rows.size() == 1 && kpis.size() < 8) {
            List<Object> row = rows.get(0);
            for (int c = 0; c < cols.size() && c < row.size() && kpis.size() < 8; c++) {
                if (row.get(c) != null) {
                    kpis.add(new StructuredReport.KpiCard(cols.get(c), String.valueOf(row.get(c)), item.id()));
                }
            }
        }

        if (rows.size() >= 2 && cols.size() >= 2 && charts.size() < 6) {
            String xCol = cols.get(0);
            String yCol = cols.get(1);
            boolean isTimeSeries = xCol.toLowerCase().contains("date") || xCol.toLowerCase().contains("day")
                    || xCol.toLowerCase().contains("month");
            List<Map<String, Object>> series = new ArrayList<>();
            for (List<Object> row : rows) {
                if (row.size() < 2) continue;
                Map<String, Object> pt = new LinkedHashMap<>();
                pt.put("x", row.get(0));
                pt.put("y", row.get(1));
                series.add(pt);
            }
            charts.add(new StructuredReport.ChartSpec(
                    isTimeSeries ? "line" : "bar",
                    item.title(),
                    xCol,
                    yCol,
                    item.id(),
                    series
            ));
        }
    }
}
