package io.dataanaagent.semantic;

import io.dataanaagent.spi.domain.AnalysisStrategy;
import io.dataanaagent.spi.domain.DomainContext;
import io.dataanaagent.spi.domain.DomainProvider;
import io.dataanaagent.spi.domain.KnowledgeDocument;
import io.dataanaagent.spi.domain.KnowledgeProvider;
import io.dataanaagent.spi.domain.MetricDefinition;
import io.dataanaagent.spi.domain.MetricRelationship;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Declarative implementation of {@link DomainProvider} and {@link KnowledgeProvider}
 * backed by a validated {@link SemanticModel}.
 */
public final class DeclarativeDomainProvider implements DomainProvider, KnowledgeProvider {

    private final SemanticModel model;
    private final DomainContext context;

    public DeclarativeDomainProvider(SemanticModel model) {
        this.model = model;
        this.context = model.toDomainContext();
    }

    @Override
    public String domainId() {
        return model.domainId();
    }

    @Override
    public DomainContext loadContext(String tenantId, String projectId) {
        return context;
    }

    @Override
    public List<AnalysisStrategy> strategies() {
        return model.strategies();
    }

    public Optional<MetricDefinition> resolveMetric(String nameOrAlias) {
        return context.findMetric(nameOrAlias);
    }

    public List<MetricRelationship> decompositionFor(String metricId) {
        return model.metricRelationships().stream()
                .filter(r -> r.parentMetricId().equalsIgnoreCase(metricId))
                .toList();
    }

    public String buildSqlHintForMetric(String metricIdOrAlias) {
        return resolveMetric(metricIdOrAlias)
                .map(m -> "Metric '" + m.name() + "' (" + m.id() + "): "
                        + m.expression() + " FROM dataset '" + m.datasetId() + "' [" + m.unit() + "]")
                .orElse("Unknown metric: " + metricIdOrAlias);
    }

    @Override
    public List<KnowledgeDocument> search(String domainId, String query, int maxResults) {
        if (domainId != null && !domainId.equals(model.domainId())) {
            return List.of();
        }
        if (query == null || query.isBlank()) {
            return model.knowledgeDocuments().subList(0, Math.min(maxResults, model.knowledgeDocuments().size()));
        }
        String q = query.toLowerCase(Locale.ROOT);
        List<KnowledgeDocument> hits = new ArrayList<>();
        for (KnowledgeDocument doc : model.knowledgeDocuments()) {
            boolean match = doc.title().toLowerCase(Locale.ROOT).contains(q)
                    || doc.content().toLowerCase(Locale.ROOT).contains(q)
                    || doc.tags().stream().anyMatch(t -> t.toLowerCase(Locale.ROOT).contains(q));
            if (match) {
                hits.add(doc);
                if (hits.size() >= maxResults) break;
            }
        }
        return hits;
    }

    @Override
    public List<KnowledgeDocument> listAll(String domainId) {
        if (domainId != null && !domainId.equals(model.domainId())) {
            return List.of();
        }
        return model.knowledgeDocuments();
    }
}
