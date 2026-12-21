package io.dataanaagent.spi.domain;

import java.util.List;
import java.util.Map;

/**
 * Provides domain-specific metadata, semantic definitions, and analysis strategies
 * without coupling the core engine to any particular industry or schema.
 */
public interface DomainProvider {
    String domainId();
    DomainContext loadContext(String tenantId, String projectId);
    List<AnalysisStrategy> strategies();
    default Map<String, String> defaultPromptVariables() {
        return Map.of();
    }
}
