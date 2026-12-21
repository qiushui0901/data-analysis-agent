package io.dataanaagent.spi.domain;

import java.util.List;

/**
 * Definition of a whitelisted queryable dataset/table and its safety boundaries.
 */
public record DatasetDefinition(
        String id,
        String tableName,
        String engine,
        String description,
        String dateColumn,
        String dateFormat,
        String tenantColumn,
        int maxScanDays,
        boolean requireDateFilter,
        boolean readOnly,
        List<ColumnDefinition> columns
) {
    public DatasetDefinition {
        engine = (engine == null || engine.isBlank()) ? "jdbc" : engine.toLowerCase();
        dateFormat = (dateFormat == null || dateFormat.isBlank()) ? "yyyy-MM-dd" : dateFormat;
        maxScanDays = maxScanDays <= 0 ? 62 : maxScanDays;
        columns = columns == null ? List.of() : List.copyOf(columns);
    }

    public record ColumnDefinition(
            String name,
            String type,
            String description,
            boolean filterable,
            boolean groupable,
            List<String> allowedValues
    ) {
        public ColumnDefinition {
            allowedValues = allowedValues == null ? List.of() : List.copyOf(allowedValues);
        }
    }
}
