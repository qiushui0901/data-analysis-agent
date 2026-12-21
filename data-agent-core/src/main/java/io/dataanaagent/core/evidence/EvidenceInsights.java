package io.dataanaagent.core.evidence;

import io.dataanaagent.spi.tool.TabularData;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic, domain-agnostic quantitative insight generator:
 * - Period-over-period delta & growth rate (guards against zero base);
 * - Additive attribution / contribution decomposition across dimensions;
 * - Concentration (top-K share) and min/max trend extrema.
 */
public final class EvidenceInsights {

    public record DriverContribution(
            String dimensionValue,
            BigDecimal currentValue,
            BigDecimal baselineValue,
            BigDecimal delta,
            BigDecimal contributionSharePct
    ) {}

    public record Insight(
            String evidenceId,
            String kind,
            String metricColumn,
            String dimensionColumn,
            List<String> statements,
            List<DriverContribution> drivers
    ) {
        public Insight {
            statements = statements == null ? List.of() : List.copyOf(statements);
            drivers = drivers == null ? List.of() : List.copyOf(drivers);
        }
    }

    private EvidenceInsights() {}

    public static List<Insight> analyze(List<EvidenceItem> items) {
        List<Insight> out = new ArrayList<>();
        if (items == null) return out;
        for (EvidenceItem item : items) {
            if (item == null || item.data() == null || item.data().rows().isEmpty()) continue;
            analyzeSingle(item, out);
        }
        return out;
    }

    private static void analyzeSingle(EvidenceItem item, List<Insight> out) {
        TabularData table = item.data();
        List<String> cols = table.columns();
        List<List<Object>> rows = table.rows();
        if (cols.isEmpty() || rows.isEmpty()) return;

        // Detect comparative columns (e.g. current & baseline / previous) for attribution decomposition
        int currentIdx = findColumnIndex(cols, "current", "curr", "actual");
        int baseIdx = findColumnIndex(cols, "baseline", "previous", "prev", "base");
        if (currentIdx >= 0 && baseIdx >= 0 && currentIdx != baseIdx) {
            int dimIdx = firstNonNumericColumn(cols, rows, currentIdx, baseIdx);
            BigDecimal totalDelta = BigDecimal.ZERO;
            BigDecimal totalCurr = BigDecimal.ZERO;
            BigDecimal totalBase = BigDecimal.ZERO;
            List<DriverContribution> rawDrivers = new ArrayList<>();
            for (List<Object> row : rows) {
                BigDecimal curr = toDecimal(row, currentIdx);
                BigDecimal base = toDecimal(row, baseIdx);
                if (curr == null || base == null) continue;
                BigDecimal delta = curr.subtract(base);
                totalCurr = totalCurr.add(curr);
                totalBase = totalBase.add(base);
                totalDelta = totalDelta.add(delta);
                String dimVal = dimIdx >= 0 && dimIdx < row.size() && row.get(dimIdx) != null
                        ? String.valueOf(row.get(dimIdx)) : "ALL";
                rawDrivers.add(new DriverContribution(dimVal, curr, base, delta, BigDecimal.ZERO));
            }
            if (!rawDrivers.isEmpty()) {
                BigDecimal denom = totalDelta;
                List<DriverContribution> ranked = new ArrayList<>();
                for (DriverContribution d : rawDrivers) {
                    BigDecimal share = denom.compareTo(BigDecimal.ZERO) == 0
                            ? BigDecimal.ZERO
                            : d.delta().multiply(BigDecimal.valueOf(100))
                            .divide(denom, 2, RoundingMode.HALF_UP);
                    ranked.add(new DriverContribution(d.dimensionValue(), d.currentValue(), d.baselineValue(), d.delta(), share));
                }
                ranked.sort(Comparator.comparing((DriverContribution d) -> d.delta().abs()).reversed());
                List<String> lines = new ArrayList<>();
                String pctNote = totalBase.compareTo(BigDecimal.ZERO) == 0
                        ? "N/A (zero baseline)"
                        : totalDelta.multiply(BigDecimal.valueOf(100)).divide(totalBase, 2, RoundingMode.HALF_UP) + "%";
                lines.add(String.format("[%s] Total changed from %s to %s (delta %s, %s).",
                        item.id(), strip(totalBase), strip(totalCurr), signed(totalDelta), pctNote));
                DriverContribution top = ranked.get(0);
                lines.add(String.format("[%s] Primary driver: %s (delta %s, contribution share %s%%).",
                        item.id(), top.dimensionValue(), signed(top.delta()), strip(top.contributionSharePct())));
                out.add(new Insight(item.id(), "ATTRIBUTION", cols.get(currentIdx),
                        dimIdx >= 0 ? cols.get(dimIdx) : null, lines, ranked.subList(0, Math.min(5, ranked.size()))));
                return;
            }
        }

        // Otherwise compute general distribution / trend summary on first numeric column
        int numIdx = firstNumericColumn(cols, rows);
        int dimIdx = firstNonNumericColumn(cols, rows, numIdx, -1);
        if (numIdx < 0) return;

        BigDecimal sum = BigDecimal.ZERO;
        BigDecimal maxVal = null;
        BigDecimal minVal = null;
        String maxLabel = "";
        String minLabel = "";
        List<Map.Entry<String, BigDecimal>> entries = new ArrayList<>();

        for (int r = 0; r < rows.size(); r++) {
            List<Object> row = rows.get(r);
            BigDecimal val = toDecimal(row, numIdx);
            if (val == null) continue;
            String label = dimIdx >= 0 && dimIdx < row.size() && row.get(dimIdx) != null
                    ? String.valueOf(row.get(dimIdx)) : "row-" + (r + 1);
            sum = sum.add(val);
            entries.add(Map.entry(label, val));
            if (maxVal == null || val.compareTo(maxVal) > 0) {
                maxVal = val;
                maxLabel = label;
            }
            if (minVal == null || val.compareTo(minVal) < 0) {
                minVal = val;
                minLabel = label;
            }
        }
        if (entries.isEmpty()) return;

        List<String> lines = new ArrayList<>();
        String metricCol = cols.get(numIdx);
        if (entries.size() == 1) {
            lines.add(String.format("[%s] %s = %s.", item.id(), metricCol, strip(sum)));
        } else {
            lines.add(String.format("[%s] %s across %d groups: total=%s, max=%s (%s), min=%s (%s).",
                    item.id(), metricCol, entries.size(), strip(sum), strip(maxVal), maxLabel, strip(minVal), minLabel));
            if (sum.compareTo(BigDecimal.ZERO) > 0 && maxVal != null) {
                BigDecimal topShare = maxVal.multiply(BigDecimal.valueOf(100)).divide(sum, 2, RoundingMode.HALF_UP);
                lines.add(String.format("[%s] Top segment '%s' accounts for %s%% of %s.",
                        item.id(), maxLabel, strip(topShare), metricCol));
            }
        }
        out.add(new Insight(item.id(), "SUMMARY", metricCol, dimIdx >= 0 ? cols.get(dimIdx) : null, lines, List.of()));
    }

    private static int findColumnIndex(List<String> cols, String... keywords) {
        for (int i = 0; i < cols.size(); i++) {
            String lower = cols.get(i).toLowerCase();
            for (String kw : keywords) {
                if (lower.contains(kw)) return i;
            }
        }
        return -1;
    }

    private static int firstNumericColumn(List<String> cols, List<List<Object>> rows) {
        for (int c = 0; c < cols.size(); c++) {
            String name = cols.get(c).toLowerCase();
            if (name.endsWith("_id") || name.equals("id") || name.contains("date")) continue;
            for (List<Object> row : rows) {
                if (toDecimal(row, c) != null) return c;
            }
        }
        return -1;
    }

    private static int firstNonNumericColumn(List<String> cols, List<List<Object>> rows, int skip1, int skip2) {
        for (int c = 0; c < cols.size(); c++) {
            if (c == skip1 || c == skip2) continue;
            if (!rows.isEmpty() && c < rows.get(0).size() && toDecimal(rows.get(0), c) == null) {
                return c;
            }
        }
        return -1;
    }

    private static BigDecimal toDecimal(List<Object> row, int index) {
        if (index < 0 || index >= row.size()) return null;
        Object raw = row.get(index);
        if (raw == null) return null;
        if (raw instanceof BigDecimal bd) return bd;
        if (raw instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        try {
            return new BigDecimal(String.valueOf(raw).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String strip(BigDecimal v) {
        if (v == null) return "0";
        return v.stripTrailingZeros().toPlainString();
    }

    private static String signed(BigDecimal v) {
        if (v == null) return "0";
        String plain = strip(v);
        return v.compareTo(BigDecimal.ZERO) > 0 ? "+" + plain : plain;
    }
}
