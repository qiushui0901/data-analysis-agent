package io.dataanaagent.spi.domain;

import java.util.List;

/**
 * Relationship between a parent metric and its constituent child metrics or drilldown dimensions.
 */
public record MetricRelationship(
        String parentMetricId,
        RelationType type,
        List<String> childMetricIds,
        List<String> drilldownDimensions,
        String formulaNote
) {
    public enum RelationType {
        MULTIPLICATIVE,
        ADDITIVE,
        RATIO,
        DRILLDOWN
    }

    public MetricRelationship {
        childMetricIds = childMetricIds == null ? List.of() : List.copyOf(childMetricIds);
        drilldownDimensions = drilldownDimensions == null ? List.of() : List.copyOf(drilldownDimensions);
    }
}
