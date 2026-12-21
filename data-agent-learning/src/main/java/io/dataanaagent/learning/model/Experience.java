package io.dataanaagent.learning.model;

import java.time.Instant;
import java.util.List;

/**
 * Scope-isolated, versioned analytical lesson with explicit lifecycle and expiration.
 */
public record Experience(
        String id,
        ExperienceScope scope,
        ExperienceStatus status,
        String tenantId,
        String domainId,
        String projectId,
        String userId,
        String title,
        String lesson,
        List<String> tags,
        int version,
        double confidence,
        String sourceRunId,
        Instant createdAt,
        Instant expiresAt
) {
    public Experience {
        tags = tags == null ? List.of() : List.copyOf(tags);
        version = Math.max(1, version);
    }

    public boolean isExpired(Instant now) {
        return status == ExperienceStatus.EXPIRED || (expiresAt != null && now.isAfter(expiresAt));
    }

    public Experience withStatus(ExperienceStatus nextStatus) {
        return new Experience(id, scope, nextStatus, tenantId, domainId, projectId, userId,
                title, lesson, tags, version + 1, confidence, sourceRunId, createdAt, expiresAt);
    }
}
