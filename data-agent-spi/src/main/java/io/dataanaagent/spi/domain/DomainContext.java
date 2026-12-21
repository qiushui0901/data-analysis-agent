package io.dataanaagent.spi.domain;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Immutable snapshot of a domain's datasets, metrics, dimensions, relationships, and knowledge.
 */
public record DomainContext(
        String domainId,
        String displayName,
        String description,
        String timezone,
        List<DatasetDefinition> datasets,
        List<MetricDefinition> metrics,
        List<MetricRelationship> metricRelationships,
        List<DimensionDefinition> dimensions,
        List<AnalysisStrategy> strategies,
        List<KnowledgeDocument> knowledgeDocuments,
        Map<String, String> domainPrompts
) {
    public DomainContext {
        datasets = datasets == null ? List.of() : List.copyOf(datasets);
        metrics = metrics == null ? List.of() : List.copyOf(metrics);
        metricRelationships = metricRelationships == null ? List.of() : List.copyOf(metricRelationships);
        dimensions = dimensions == null ? List.of() : List.copyOf(dimensions);
        strategies = strategies == null ? List.of() : List.copyOf(strategies);
        knowledgeDocuments = knowledgeDocuments == null ? List.of() : List.copyOf(knowledgeDocuments);
        domainPrompts = domainPrompts == null ? Map.of() : Map.copyOf(domainPrompts);
        timezone = (timezone == null || timezone.isBlank()) ? "UTC" : timezone;
    }

    public Optional<DatasetDefinition> findDataset(String tableName) {
        if (tableName == null) return Optional.empty();
        String normalized = tableName.trim().toLowerCase();
        return datasets.stream()
                .filter(d -> d.tableName().toLowerCase().equals(normalized)
                        || d.id().toLowerCase().equals(normalized))
                .findFirst();
    }

    public Optional<MetricDefinition> findMetric(String metricIdOrAlias) {
        if (metricIdOrAlias == null) return Optional.empty();
        String key = metricIdOrAlias.trim().toLowerCase();
        return metrics.stream()
                .filter(m -> m.id().toLowerCase().equals(key)
                        || m.name().toLowerCase().equals(key)
                        || m.aliases().stream().anyMatch(a -> a.toLowerCase().equals(key)))
                .findFirst();
    }
}
