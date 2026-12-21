package io.dataanaagent.spi.domain;

import java.util.List;

/**
 * Read-only provider for domain knowledge documents (metric definitions, business rules, caveats).
 */
public interface KnowledgeProvider {
    List<KnowledgeDocument> search(String domainId, String query, int maxResults);
    List<KnowledgeDocument> listAll(String domainId);
}
