package io.dataanaagent.spi.domain;

import java.util.List;

/**
 * A structured knowledge article attached to a domain.
 */
public record KnowledgeDocument(
        String id,
        String domainId,
        String title,
        String category,
        String content,
        List<String> tags
) {
    public KnowledgeDocument {
        tags = tags == null ? List.of() : List.copyOf(tags);
    }
}
