package io.dataanaagent.learning;

import io.dataanaagent.learning.model.Experience;
import io.dataanaagent.learning.model.ExperienceScope;
import io.dataanaagent.learning.model.ExperienceStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Storage contract for scope-isolated analytical experiences with lifecycle management.
 */
public interface ExperienceStore {
    void save(Experience experience);
    Optional<Experience> findById(String id);
    Experience transitionStatus(String id, ExperienceStatus nextStatus);
    List<Experience> queryActive(String tenantId, String domainId, String projectId, String userId, Instant now);
    List<Experience> listByScope(ExperienceScope scope);
}
