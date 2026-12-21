package io.dataanaagent.spi.tool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Domain-agnostic tabular query result carried inside tool results and evidence items.
 */
public record TabularData(
        List<String> columns,
        List<List<Object>> rows,
        String sql,
        String engine,
        String dateRange,
        boolean truncated,
        Map<String, Object> metadata
) {
    public TabularData {
        columns = columns == null ? List.of() : List.copyOf(columns);
        rows = rows == null ? List.of() : rows.stream()
                .map(r -> r == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(r)))
                .toList();
        metadata = metadata == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    public int rowCount() {
        return rows.size();
    }
}
