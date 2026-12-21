package io.dataanaagent.spi.domain;

import java.util.List;

/**
 * Business metric definition in the declarative semantic layer.
 */
public record MetricDefinition(
        String id,
        String name,
        String description,
        String datasetId,
        String expression,
        String unit,
        String aggregationType,
        boolean additive,
        List<String> aliases
) {
    public MetricDefinition {
        aliases = aliases == null ? List.of() : List.copyOf(aliases);
    }
}
