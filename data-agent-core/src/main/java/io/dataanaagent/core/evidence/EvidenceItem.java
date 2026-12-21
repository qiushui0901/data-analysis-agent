package io.dataanaagent.core.evidence;

import io.dataanaagent.spi.tool.TabularData;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Verified evidence artifact produced by a tool execution or safely reused from a completed parent run.
 */
public record EvidenceItem(
        String id,
        String toolName,
        String title,
        TabularData data,
        Instant collectedAt,
        boolean reused,
        String reusedFromRunId,
        String reusedFromEvidenceId,
        List<String> requiredPermissions,
        Map<String, Object> scope
) {
    public EvidenceItem {
        requiredPermissions = requiredPermissions == null ? List.of() : List.copyOf(requiredPermissions);
        scope = scope == null ? Map.of() : Map.copyOf(scope);
        collectedAt = collectedAt == null ? Instant.now() : collectedAt;
    }

    public boolean truncated() {
        return data != null && data.truncated();
    }

    public int rowCount() {
        return data == null ? 0 : data.rowCount();
    }
}
