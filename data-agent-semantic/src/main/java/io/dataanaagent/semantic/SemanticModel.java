package io.dataanaagent.semantic;

import io.dataanaagent.spi.domain.AnalysisStrategy;
import io.dataanaagent.spi.domain.DatasetDefinition;
import io.dataanaagent.spi.domain.DimensionDefinition;
import io.dataanaagent.spi.domain.DomainContext;
import io.dataanaagent.spi.domain.KnowledgeDocument;
import io.dataanaagent.spi.domain.MetricDefinition;
import io.dataanaagent.spi.domain.MetricRelationship;

import java.util.List;
import java.util.Map;

/**
 * In-memory representation of a declarative YAML/JSON domain and semantic model.
 */
public record SemanticModel(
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
    public DomainContext toDomainContext() {
        return new DomainContext(
                domainId, displayName, description, timezone,
                datasets, metrics, metricRelationships, dimensions,
                strategies, knowledgeDocuments, domainPrompts
        );
    }
}
