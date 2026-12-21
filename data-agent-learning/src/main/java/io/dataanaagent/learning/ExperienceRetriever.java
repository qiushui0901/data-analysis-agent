package io.dataanaagent.learning;

import io.dataanaagent.learning.model.Experience;

import java.time.Clock;
import java.util.Comparator;
import java.util.List;

/**
 * Retrieves active, non-expired experiences strictly matching the caller's isolation scope.
 */
public final class ExperienceRetriever {

    private final ExperienceStore store;
    private final Clock clock;

    public ExperienceRetriever(ExperienceStore store, Clock clock) {
        this.store = store;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public List<Experience> retrieve(String tenantId, String domainId, String projectId, String userId, int limit) {
        return store.queryActive(tenantId, domainId, projectId, userId, clock.instant()).stream()
                .sorted(Comparator.comparingDouble(Experience::confidence).reversed())
                .limit(Math.max(1, limit))
                .toList();
    }

    public List<String> retrieveAsPromptLines(String tenantId, String domainId, String projectId, String userId, int limit) {
        return retrieve(tenantId, domainId, projectId, userId, limit).stream()
                .map(e -> "[" + e.scope() + "] " + e.lesson())
                .toList();
    }
}
