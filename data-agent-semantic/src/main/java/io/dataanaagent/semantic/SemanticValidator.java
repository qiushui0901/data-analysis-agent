package io.dataanaagent.semantic;

import io.dataanaagent.spi.domain.DatasetDefinition;
import io.dataanaagent.spi.domain.DimensionDefinition;
import io.dataanaagent.spi.domain.MetricDefinition;
import io.dataanaagent.spi.domain.MetricRelationship;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Validates referential integrity and safety constraints of a declarative {@link SemanticModel}.
 */
public final class SemanticValidator {

    private SemanticValidator() {}

    public static List<String> validate(SemanticModel model) {
        List<String> errors = new ArrayList<>();
        if (model == null) {
            return List.of("SemanticModel cannot be null");
        }
        if (model.domainId() == null || model.domainId().isBlank()) {
            errors.add("domainId is required");
        }
        Set<String> datasetIds = new HashSet<>();
        for (DatasetDefinition ds : model.datasets()) {
            if (ds.id() == null || ds.id().isBlank()) errors.add("Dataset id is required");
            else datasetIds.add(ds.id());
            if (ds.tableName() == null || ds.tableName().isBlank()) errors.add("Dataset tableName is required for " + ds.id());
            if (ds.maxScanDays() <= 0) errors.add("Dataset maxScanDays must be positive for " + ds.id());
        }

        Set<String> metricIds = new HashSet<>();
        for (MetricDefinition m : model.metrics()) {
            if (m.id() == null || m.id().isBlank()) errors.add("Metric id is required");
            else metricIds.add(m.id());
            if (m.datasetId() != null && !m.datasetId().isBlank() && !datasetIds.contains(m.datasetId())) {
                errors.add("Metric '" + m.id() + "' references unknown datasetId '" + m.datasetId() + "'");
            }
        }

        Set<String> dimensionIds = new HashSet<>();
        for (DimensionDefinition d : model.dimensions()) {
            if (d.id() == null || d.id().isBlank()) errors.add("Dimension id is required");
            else dimensionIds.add(d.id());
            if (d.datasetId() != null && !d.datasetId().isBlank() && !datasetIds.contains(d.datasetId())) {
                errors.add("Dimension '" + d.id() + "' references unknown datasetId '" + d.datasetId() + "'");
            }
        }

        for (MetricRelationship rel : model.metricRelationships()) {
            if (!metricIds.contains(rel.parentMetricId())) {
                errors.add("MetricRelationship parent '" + rel.parentMetricId() + "' not found in metrics");
            }
            for (String child : rel.childMetricIds()) {
                if (!metricIds.contains(child)) {
                    errors.add("MetricRelationship child '" + child + "' not found in metrics");
                }
            }
            for (String dim : rel.drilldownDimensions()) {
                if (!dimensionIds.contains(dim)) {
                    errors.add("MetricRelationship drilldown dimension '" + dim + "' not found in dimensions");
                }
            }
        }
        return List.copyOf(errors);
    }
}
