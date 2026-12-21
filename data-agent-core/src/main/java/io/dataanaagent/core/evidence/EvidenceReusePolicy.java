package io.dataanaagent.core.evidence;

import io.dataanaagent.spi.security.AuthorizationProvider;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Safe, opt-in evidence reuse policy for follow-up runs:
 * - Same tenant, owner, session, and domain;
 * - Within configured freshness TTL;
 * - Never reuses truncated or already-chained evidence;
 * - Scope containment check (follow-up may not broaden date range or ask for fresh refresh);
 * - Fresh authorization check via {@link AuthorizationProvider} for every reused item.
 */
public final class EvidenceReusePolicy {

    private static final Pattern FOLLOW_UP_PHRASES = Pattern.compile(
            "(?is).*(?:why|break\\s*down|drill\\s*down|same\\s*period|that|those|previous|above|follow.?up|compare|"
                    + "为什么|原因|归因|拆解|展开|对比|同口径|上一轮|上述|继续|那.*呢|分别).*");
    private static final Pattern FORCE_REFRESH = Pattern.compile(
            "(?is).*(?:refresh|re-?query|re-?run|latest|real-?time|重新查|刷新|重跑|最新).*");
    private static final Pattern ISO_DATE = Pattern.compile("\\b(20\\d{2}-\\d{2}-\\d{2})\\b");

    private final Duration freshnessTtl;
    private final Clock clock;

    public EvidenceReusePolicy(Duration freshnessTtl, Clock clock) {
        this.freshnessTtl = freshnessTtl == null ? Duration.ofHours(24) : freshnessTtl;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public EvidenceReusePolicy() {
        this(Duration.ofHours(24), Clock.systemUTC());
    }

    public boolean isFollowUp(String previousQuestion, String newQuestion, Boolean explicitFollowUp) {
        if (previousQuestion == null || previousQuestion.isBlank() || newQuestion == null || newQuestion.isBlank()) {
            return false;
        }
        if (explicitFollowUp != null) {
            return explicitFollowUp;
        }
        return FOLLOW_UP_PHRASES.matcher(newQuestion.trim()).matches();
    }

    public List<EvidenceItem> selectReusable(String tenantId,
                                             String ownerId,
                                             String domainId,
                                             String sourceRunId,
                                             String previousQuestion,
                                             String newQuestion,
                                             Boolean explicitFollowUp,
                                             List<EvidenceItem> sourceEvidence,
                                             AuthorizationProvider auth) {
        if (sourceEvidence == null || sourceEvidence.isEmpty() || auth == null) {
            return List.of();
        }
        if (!isFollowUp(previousQuestion, newQuestion, explicitFollowUp)) {
            return List.of();
        }
        if (FORCE_REFRESH.matcher(newQuestion).matches()) {
            return List.of();
        }
        if (!datesContained(previousQuestion, newQuestion)) {
            return List.of();
        }

        Instant cutoff = clock.instant().minus(freshnessTtl);
        List<EvidenceItem> reused = new ArrayList<>();
        int idx = 1;
        for (EvidenceItem item : sourceEvidence) {
            if (item == null || item.truncated() || item.rowCount() == 0 || item.reused()) {
                continue;
            }
            if (item.collectedAt().isBefore(cutoff)) {
                continue;
            }
            boolean permitted = true;
            List<String> perms = item.requiredPermissions().isEmpty()
                    ? List.of("tool:" + item.toolName())
                    : item.requiredPermissions();
            for (String perm : perms) {
                if (!auth.isAllowed(tenantId, ownerId, domainId, perm, item.scope())) {
                    permitted = false;
                    break;
                }
            }
            if (!permitted) {
                continue;
            }
            reused.add(new EvidenceItem(
                    "E" + idx++,
                    item.toolName(),
                    item.title(),
                    item.data(),
                    item.collectedAt(),
                    true,
                    sourceRunId,
                    item.id(),
                    item.requiredPermissions(),
                    item.scope()
            ));
        }
        return reused;
    }

    private boolean datesContained(String previousQuestion, String newQuestion) {
        Set<String> prevDates = extractDates(previousQuestion);
        Set<String> newDates = extractDates(newQuestion);
        return newDates.isEmpty() || prevDates.containsAll(newDates);
    }

    private Set<String> extractDates(String text) {
        Set<String> dates = new LinkedHashSet<>();
        Matcher m = ISO_DATE.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            dates.add(m.group(1));
        }
        return dates;
    }
}
