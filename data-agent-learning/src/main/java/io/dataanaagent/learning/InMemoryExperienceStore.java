package io.dataanaagent.learning;

import io.dataanaagent.learning.model.Experience;
import io.dataanaagent.learning.model.ExperienceScope;
import io.dataanaagent.learning.model.ExperienceStatus;

import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory implementation of {@link ExperienceStore} enforcing strict scope isolation
 * and controlled lifecycle transitions (CANDIDATE -> VERIFIED -> TRIAL -> ACTIVE -> DEPRECATED/EXPIRED).
 */
public final class InMemoryExperienceStore implements ExperienceStore {

    private static final Map<ExperienceStatus, Set<ExperienceStatus>> ALLOWED = new EnumMap<>(ExperienceStatus.class);

    static {
        ALLOWED.put(ExperienceStatus.CANDIDATE, EnumSet.of(ExperienceStatus.VERIFIED, ExperienceStatus.DEPRECATED, ExperienceStatus.EXPIRED));
        ALLOWED.put(ExperienceStatus.VERIFIED, EnumSet.of(ExperienceStatus.TRIAL, ExperienceStatus.ACTIVE, ExperienceStatus.DEPRECATED, ExperienceStatus.EXPIRED));
        ALLOWED.put(ExperienceStatus.TRIAL, EnumSet.of(ExperienceStatus.ACTIVE, ExperienceStatus.DEPRECATED, ExperienceStatus.EXPIRED));
        ALLOWED.put(ExperienceStatus.ACTIVE, EnumSet.of(ExperienceStatus.DEPRECATED, ExperienceStatus.EXPIRED));
        ALLOWED.put(ExperienceStatus.DEPRECATED, EnumSet.of(ExperienceStatus.EXPIRED));
        ALLOWED.put(ExperienceStatus.EXPIRED, EnumSet.noneOf(ExperienceStatus.class));
    }

    private final Map<String, Experience> store = new ConcurrentHashMap<>();

    @Override
    public void save(Experience experience) {
        Objects.requireNonNull(experience, "experience");
        store.put(experience.id(), experience);
    }

    @Override
    public Optional<Experience> findById(String id) {
        return Optional.ofNullable(store.get(id));
    }

    @Override
    public Experience transitionStatus(String id, ExperienceStatus nextStatus) {
        Experience existing = store.get(id);
        if (existing == null) {
            throw new IllegalArgumentException("Experience not found: " + id);
        }
        Experience updated = transition(existing, nextStatus);
        store.put(id, updated);
        return updated;
    }

    public static Experience transition(Experience existing, ExperienceStatus nextStatus) {
        if (!ALLOWED.getOrDefault(existing.status(), Set.of()).contains(nextStatus)) {
            throw new IllegalStateException("Illegal experience lifecycle transition: "
                    + existing.status() + " -> " + nextStatus);
        }
        return existing.withStatus(nextStatus);
    }

    @Override
    public List<Experience> queryActive(String tenantId, String domainId, String projectId, String userId, Instant now) {
        Instant ts = now == null ? Instant.now() : now;
        return store.values().stream()
                .filter(e -> e.status() == ExperienceStatus.ACTIVE && !e.isExpired(ts))
                .filter(e -> matchesScope(e, tenantId, domainId, projectId, userId))
                .toList();
    }

    @Override
    public List<Experience> listByScope(ExperienceScope scope) {
        return store.values().stream()
                .filter(e -> e.scope() == scope)
                .toList();
    }

    public static boolean matchesScope(Experience exp, String tenantId, String domainId, String projectId, String userId) {
        return switch (exp.scope()) {
            case CORE, TOOL -> true;
            case DOMAIN -> Objects.equals(exp.domainId(), domainId)
                    && (exp.tenantId() == null || Objects.equals(exp.tenantId(), tenantId));
            case PROJECT -> Objects.equals(exp.tenantId(), tenantId)
                    && Objects.equals(exp.domainId(), domainId)
                    && Objects.equals(exp.projectId(), projectId);
            case USER -> Objects.equals(exp.tenantId(), tenantId)
                    && Objects.equals(exp.userId(), userId)
                    && (exp.domainId() == null || Objects.equals(exp.domainId(), domainId));
        };
    }
}
