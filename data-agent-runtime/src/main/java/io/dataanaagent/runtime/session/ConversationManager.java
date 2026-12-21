package io.dataanaagent.runtime.session;

import io.dataanaagent.spi.security.AuthorizationProvider;
import io.dataanaagent.spi.storage.SessionMemory;
import io.dataanaagent.spi.storage.SessionStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Manages short-term multi-turn conversation memory strictly isolated by
 * {@code (tenantId, ownerId, sessionId)}:
 * - Supports inheriting, editing, and resetting active filter conditions;
 * - Automatically clears stale filters and evidence references on domain switch;
 * - Enforces configurable TTL and timezone-aware same-day freshness;
 * - Re-checks {@link AuthorizationProvider} before returning reusable evidence references.
 */
public final class ConversationManager {

    private final SessionStore store;
    private final Duration sessionTtl;
    private final boolean expireAcrossDayBoundary;
    private final ZoneId zoneId;
    private final Clock clock;

    public ConversationManager(SessionStore store,
                               Duration sessionTtl,
                               boolean expireAcrossDayBoundary,
                               ZoneId zoneId,
                               Clock clock) {
        this.store = store;
        this.sessionTtl = sessionTtl == null ? Duration.ofHours(24) : sessionTtl;
        this.expireAcrossDayBoundary = expireAcrossDayBoundary;
        this.zoneId = zoneId == null ? ZoneId.of("UTC") : zoneId;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public ConversationManager(SessionStore store) {
        this(store, Duration.ofHours(24), false, ZoneId.of("UTC"), Clock.systemUTC());
    }

    public Optional<SessionMemory> loadActive(String tenantId, String ownerId, String sessionId) {
        Optional<SessionMemory> raw = store.load(tenantId, ownerId, sessionId);
        if (raw.isEmpty()) return Optional.empty();
        SessionMemory mem = raw.get();
        if (!tenantId.equals(mem.tenantId()) || !ownerId.equals(mem.ownerId()) || !sessionId.equals(mem.sessionId())) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        if (mem.updatedAt() == null || mem.updatedAt().plus(sessionTtl).isBefore(now)) {
            return Optional.empty();
        }
        if (expireAcrossDayBoundary) {
            LocalDate memDay = mem.updatedAt().atZone(zoneId).toLocalDate();
            LocalDate today = now.atZone(zoneId).toLocalDate();
            if (!memDay.equals(today)) {
                return Optional.empty();
            }
        }
        return Optional.of(mem);
    }

    /**
     * Resolves inherited conditions for a target domain.
     * Switching domains unconditionally wipes old domain filters and evidence refs.
     */
    public Map<String, String> resolveInheritedFilters(String tenantId,
                                                       String ownerId,
                                                       String sessionId,
                                                       String targetDomainId,
                                                       Map<String, String> overrides,
                                                       boolean reset) {
        if (reset) {
            store.delete(tenantId, ownerId, sessionId);
            return overrides == null ? Map.of() : Map.copyOf(overrides);
        }
        Map<String, String> merged = new LinkedHashMap<>();
        loadActive(tenantId, ownerId, sessionId).ifPresent(mem -> {
            if (targetDomainId.equals(mem.domainId())) {
                merged.putAll(mem.activeFilters());
            }
        });
        if (overrides != null) {
            for (Map.Entry<String, String> e : overrides.entrySet()) {
                if (e.getValue() == null || e.getValue().isBlank()) {
                    merged.remove(e.getKey());
                } else {
                    merged.put(e.getKey(), e.getValue());
                }
            }
        }
        return java.util.Collections.unmodifiableMap(merged);
    }

    public List<SessionMemory.EvidenceRef> reusableEvidenceRefs(String tenantId,
                                                                String ownerId,
                                                                String sessionId,
                                                                String targetDomainId,
                                                                AuthorizationProvider auth) {
        Optional<SessionMemory> active = loadActive(tenantId, ownerId, sessionId);
        if (active.isEmpty() || !targetDomainId.equals(active.get().domainId())) {
            return List.of();
        }
        Instant cutoff = clock.instant().minus(sessionTtl);
        List<SessionMemory.EvidenceRef> valid = new ArrayList<>();
        for (SessionMemory.EvidenceRef ref : active.get().evidenceRefs()) {
            if (!targetDomainId.equals(ref.domainId())) continue;
            if (ref.collectedAt() == null || ref.collectedAt().isBefore(cutoff)) continue;
            if (auth != null) {
                boolean ok = true;
                List<String> perms = ref.requiredPermissions().isEmpty()
                        ? List.of("tool:" + ref.toolName()) : ref.requiredPermissions();
                for (String perm : perms) {
                    if (!auth.isAllowed(tenantId, ownerId, targetDomainId, perm, ref.scope())) {
                        ok = false;
                        break;
                    }
                }
                if (!ok) continue;
            }
            valid.add(ref);
        }
        return List.copyOf(valid);
    }

    public SessionMemory recordTurn(String tenantId,
                                    String ownerId,
                                    String sessionId,
                                    String domainId,
                                    String runId,
                                    String goal,
                                    Map<String, String> filters,
                                    List<String> confirmedMetrics,
                                    List<SessionMemory.EvidenceRef> newEvidenceRefs) {
        Optional<SessionMemory> existing = loadActive(tenantId, ownerId, sessionId);
        Map<String, String> finalFilters = new LinkedHashMap<>();
        List<SessionMemory.EvidenceRef> refs = new ArrayList<>();

        // Only inherit prior filters/evidence if staying in the SAME domain
        if (existing.isPresent() && domainId.equals(existing.get().domainId())) {
            finalFilters.putAll(existing.get().activeFilters());
            refs.addAll(existing.get().evidenceRefs());
        }
        if (filters != null) {
            finalFilters.putAll(filters);
        }
        if (newEvidenceRefs != null) {
            refs.addAll(newEvidenceRefs);
        }
        SessionMemory updated = new SessionMemory(
                tenantId,
                ownerId,
                sessionId,
                domainId,
                runId,
                goal,
                finalFilters,
                confirmedMetrics == null ? List.of() : confirmedMetrics,
                refs,
                clock.instant()
        );
        store.save(updated);
        return updated;
    }

    public void resetSession(String tenantId, String ownerId, String sessionId) {
        store.delete(tenantId, ownerId, sessionId);
    }
}
