package io.dataanaagent.spi.domain;

import java.util.List;

/**
 * Analytical dimension used for grouping, filtering, and attribution drilldowns.
 */
public record DimensionDefinition(
        String id,
        String name,
        String datasetId,
        String columnName,
        String description,
        List<String> aliases
) {
    public DimensionDefinition {
        aliases = aliases == null ? List.of() : List.copyOf(aliases);
    }
}
