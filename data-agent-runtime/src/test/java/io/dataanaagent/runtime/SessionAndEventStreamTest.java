package io.dataanaagent.runtime;

import io.dataanaagent.runtime.session.ConversationManager;
import io.dataanaagent.runtime.stream.EventStreamService;
import io.dataanaagent.spi.event.EventEnvelope;
import io.dataanaagent.spi.event.EventSubscriber;
import io.dataanaagent.spi.storage.EventRecord;
import io.dataanaagent.spi.storage.RunRecord;
import io.dataanaagent.spi.storage.RunState;
import io.dataanaagent.spi.storage.SessionMemory;
import io.dataanaagent.spi.storage.SessionStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SessionAndEventStreamTest {

    @Test
    void conversationManagerIsolatesTenantsUsersAndClearsStateOnDomainSwitch() {
        Map<String, SessionMemory> backing = new ConcurrentHashMap<>();
        SessionStore store = new SessionStore() {
            @Override public Optional<SessionMemory> load(String t, String o, String s) { return Optional.ofNullable(backing.get(t + "|" + o + "|" + s)); }
            @Override public void save(SessionMemory m) { backing.put(m.tenantId() + "|" + m.ownerId() + "|" + m.sessionId(), m); }
            @Override public void delete(String t, String o, String s) { backing.remove(t + "|" + o + "|" + s); }
        };

        ConversationManager mgr = new ConversationManager(store, Duration.ofHours(24), false, ZoneId.of("UTC"), Clock.systemUTC());
        SessionMemory.EvidenceRef ref = new SessionMemory.EvidenceRef(
                "run-1", "E1", "ecommerce", "sql.query", "GMV", List.of("tool:sql.query"), Map.of(), Instant.now());

        mgr.recordTurn("tenant-A", "alice", "sess-1", "ecommerce", "run-1",
                "Check EU GMV", Map.of("region", "EU", "date", "2026-12-20"), List.of("gmv"), List.of(ref));

        // Same tenant + owner + domain inherits and edits conditions
        Map<String, String> inherited = mgr.resolveInheritedFilters(
                "tenant-A", "alice", "sess-1", "ecommerce", Map.of("date", "2026-12-19"), false);
        assertEquals("EU", inherited.get("region"));
        assertEquals("2026-12-19", inherited.get("date"));

        // Different user or tenant MUST NOT see alice's session even with same sessionId
        assertTrue(mgr.resolveInheritedFilters("tenant-A", "bob", "sess-1", "ecommerce", Map.of(), false).isEmpty());
        assertTrue(mgr.resolveInheritedFilters("tenant-B", "alice", "sess-1", "ecommerce", Map.of(), false).isEmpty());

        // Switching domain clears old domain filters and evidence refs
        Map<String, String> afterSwitch = mgr.resolveInheritedFilters(
                "tenant-A", "alice", "sess-1", "saas", Map.of(), false);
        assertTrue(afterSwitch.isEmpty());
        assertTrue(mgr.reusableEvidenceRefs("tenant-A", "alice", "sess-1", "saas", (t, o, d, p, s) -> true).isEmpty());

        // Explicit reset clears session
        Map<String, String> afterReset = mgr.resolveInheritedFilters(
                "tenant-A", "alice", "sess-1", "ecommerce", Map.of(), true);
        assertTrue(afterReset.isEmpty());
        assertTrue(mgr.loadActive("tenant-A", "alice", "sess-1").isEmpty());
    }

    @Test
    void eventStreamPreRegistersHealsGapsMarksSupersededClarifyAndUsesSingleSnapshotPerPoll() {
        RuntimeStateMachineAndRecoveryTest.SimpleRepo repo = new RuntimeStateMachineAndRecoveryTest.SimpleRepo();
        Instant now = Instant.now();
        String runId = "run-stream-1";
        repo.runs.put(runId, new RunRecord(runId, "t1", "u1", "s1", "demo", "standard", "v1",
                "req-1", "fp", null, "goal", "{}", "{}", RunState.RUNNING, 1L,
                null, null, now, now.plusSeconds(300), false, null, null, now, now));

        List<EventRecord> stored = new ArrayList<>();
        stored.add(new EventRecord(runId, 1, "status", "{\"message\":\"queued\"}", now));
        stored.add(new EventRecord(runId, 2, "clarify", "{\"questionId\":\"q1\",\"question\":\"Which region?\"}", now));
        stored.add(new EventRecord(runId, 3, "status", "{\"message\":\"resumed\"}", now));
        repo.events.put(runId, stored);

        List<EventEnvelope> received = new ArrayList<>();
        AtomicInteger heartbeats = new AtomicInteger(0);
        AtomicInteger authChecks = new AtomicInteger(0);
        EventSubscriber sink = new EventSubscriber() {
            @Override public void onEvent(EventEnvelope envelope) { received.add(envelope); }
            @Override public void onHeartbeat(long ts) { heartbeats.incrementAndGet(); }
        };

        try (EventStreamService stream = new EventStreamService(repo, 50L, Clock.systemUTC())) {
            // 1) Pre-register with ready=false; live publish seq=3 before activation must NOT skip seq 1 & 2
            EventStreamService.Subscription sub = stream.registerPending(runId, 0, sink, () -> {
                authChecks.incrementAndGet();
                return true;
            });
            stream.publish(runId, List.of(new EventEnvelope(runId, 3, "status", Map.of("message", "resumed"), now)));
            assertEquals(0, received.size(), "Live event before ready=true must defer to ordered replay");

            sub.activate(0); // manual poll control
            assertEquals(3, received.size());
            assertEquals(List.of(1L, 2L, 3L), received.stream().map(EventEnvelope::seq).toList());
            // Answered clarify (run is RUNNING and seq=3 exists) MUST be tagged superseded=true
            assertEquals(Boolean.TRUE, received.get(1).payload().get("superseded"));

            // 2) Deduplicate already-sent seq=3
            stream.publish(runId, List.of(new EventEnvelope(runId, 3, "status", Map.of("message", "dup"), now)));
            assertEquals(3, received.size());

            // 3) Sequence gap healing: persist seq 4 & 5, live-publish ONLY seq 5 -> stream replays seq 4 & 5 in order!
            stored.add(new EventRecord(runId, 4, "tool_started", "{\"tool\":\"sql.query\"}", now));
            stored.add(new EventRecord(runId, 5, "tool_finished", "{\"tool\":\"sql.query\"}", now));
            stream.publish(runId, List.of(new EventEnvelope(runId, 5, "tool_finished", Map.of("tool", "sql.query"), now)));
            assertEquals(List.of(1L, 2L, 3L, 4L, 5L), received.stream().map(EventEnvelope::seq).toList());

            // 4) Verify ONE pollTick performs ONE consistent pollSnapshot and ONE authCheck
            int pollsBefore = repo.pollCount.get();
            int authBefore = authChecks.get();
            sub.pollTick();
            assertEquals(pollsBefore + 1, repo.pollCount.get(), "Each pollTick must invoke pollSnapshot exactly once");
            assertEquals(authBefore + 1, authChecks.get(), "Each pollTick must invoke authCheck exactly once");
            sub.unsubscribe();
        }
    }
}
