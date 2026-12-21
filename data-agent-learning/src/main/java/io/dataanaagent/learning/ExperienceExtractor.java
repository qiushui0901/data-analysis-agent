package io.dataanaagent.learning;

import io.dataanaagent.learning.model.Experience;
import io.dataanaagent.learning.model.ExperienceScope;
import io.dataanaagent.learning.model.ExperienceStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Extracts {@link ExperienceStatus#CANDIDATE} experiences strictly from reflections
 * whose evaluation passed all hard veto gates.
 */
public final class ExperienceExtractor {

    private final ExperienceStore store;
    private final Duration defaultTtl;
    private final Clock clock;

    public ExperienceExtractor(ExperienceStore store, Duration defaultTtl, Clock clock) {
        this.store = store;
        this.defaultTtl = defaultTtl == null ? Duration.ofDays(30) : defaultTtl;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public List<Experience> extractCandidates(RunReflector.RunReflection reflection,
                                              ExperienceScope targetScope,
                                              String tenantId,
                                              String projectId,
                                              String userId) {
        if (reflection == null || !reflection.eligibleForExtraction() || reflection.candidateLessons().isEmpty()) {
            return List.of();
        }
        Instant now = clock.instant();
        List<Experience> created = new ArrayList<>();
        for (String lesson : reflection.candidateLessons()) {
            Experience exp = new Experience(
                    "exp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                    targetScope,
                    ExperienceStatus.CANDIDATE,
                    targetScope == ExperienceScope.CORE || targetScope == ExperienceScope.TOOL ? null : tenantId,
                    targetScope == ExperienceScope.CORE || targetScope == ExperienceScope.TOOL ? null : reflection.domainId(),
                    targetScope == ExperienceScope.PROJECT ? projectId : null,
                    targetScope == ExperienceScope.USER ? userId : null,
                    "Lesson from " + reflection.runId(),
                    lesson,
                    List.of(reflection.domainId(), targetScope.name().toLowerCase()),
                    1,
                    0.8,
                    reflection.runId(),
                    now,
                    now.plus(defaultTtl)
            );
            store.save(exp);
            created.add(exp);
        }
        return List.copyOf(created);
    }
}
