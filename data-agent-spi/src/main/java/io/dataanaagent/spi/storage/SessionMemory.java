package io.dataanaagent.spi.storage;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Isolated short-term conversation memory scoped strictly to (tenantId, ownerId, sessionId).
 */
public record SessionMemory(
        String tenantId,
        String ownerId,
        String sessionId,
        String domainId,
        String lastRunId,
        String lastGoal,
        Map<String, String> activeFilters,
        List<String> confirmedMetrics,
        List<EvidenceRef> evidenceRefs,
        Instant updatedAt
) {
    public SessionMemory {
        activeFilters = activeFilters == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(activeFilters));
        confirmedMetrics = confirmedMetrics == null ? List.of() : List.copyOf(confirmedMetrics);
        evidenceRefs = evidenceRefs == null ? List.of() : List.copyOf(evidenceRefs);
    }

    public record EvidenceRef(
            String runId,
            String evidenceId,
            String domainId,
            String toolName,
            String title,
            List<String> requiredPermissions,
            Map<String, Object> scope,
            Instant collectedAt
    ) {
        public EvidenceRef {
            requiredPermissions = requiredPermissions == null ? List.of() : List.copyOf(requiredPermissions);
            scope = scope == null ? Map.of() : Map.copyOf(scope);
        }
    }
}
