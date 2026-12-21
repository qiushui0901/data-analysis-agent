package io.dataanaagent.plugins.storage.memory;

import io.dataanaagent.spi.storage.EventRecord;
import io.dataanaagent.spi.storage.ModelCallAuditRecord;
import io.dataanaagent.spi.storage.RemoteCancelTicket;
import io.dataanaagent.spi.storage.RunRecord;
import io.dataanaagent.spi.storage.RunRepository;
import io.dataanaagent.spi.storage.RunState;
import io.dataanaagent.spi.storage.StepRecord;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe, zero-dependency in-memory {@link RunRepository} implementing
 * optimistic locking, lease ownership/expiry, idempotency with fingerprint check,
 * atomic event sequencing, and unique model-call deduplication.
 */
public final class InMemoryRunRepository implements RunRepository {

    private final Clock clock;
    private final Map<String, RunRecord> runs = new ConcurrentHashMap<>();
    private final Map<String, String> idempotencyIndex = new ConcurrentHashMap<>();
    private final Map<String, Map<Integer, StepRecord>> steps = new ConcurrentHashMap<>();
    private final Map<String, List<EventRecord>> events = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> eventSeq = new ConcurrentHashMap<>();
    private final Map<String, Map<String, ModelCallAuditRecord>> modelCalls = new ConcurrentHashMap<>();
    private final Map<String, RemoteCancelTicket> cancelTickets = new ConcurrentHashMap<>();

    public InMemoryRunRepository(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public InMemoryRunRepository() {
        this(Clock.systemUTC());
    }

    @Override
    public synchronized CreateResult createIdempotent(RunRecord draftRun, List<EventDraft> initialEvents) {
        String idemKey = draftRun.tenantId() + "|" + draftRun.ownerId() + "|" + draftRun.clientRequestId();
        String existingId = idempotencyIndex.get(idemKey);
        if (existingId != null) {
            RunRecord existing = runs.get(existingId);
            if (!existing.requestFingerprint().equals(draftRun.requestFingerprint())) {
                throw new IdempotencyConflictException(
                        "clientRequestId '" + draftRun.clientRequestId()
                                + "' already used with different request parameters");
            }
            return new CreateResult(existing, false, List.of());
        }
        runs.put(draftRun.runId(), draftRun);
        idempotencyIndex.put(idemKey, draftRun.runId());
        List<EventRecord> committed = appendEventsLocked(draftRun.runId(), initialEvents, draftRun.createdAt());
        return new CreateResult(draftRun, true, committed);
    }

    @Override
    public synchronized Optional<RunRecord> findRun(String runId) {
        return Optional.ofNullable(runs.get(runId));
    }

    @Override
    public synchronized Optional<RunRecord> claimLease(String runId, String leaseOwner, Instant now, Instant leaseUntil) {
        RunRecord run = runs.get(runId);
        if (run == null || run.state().isTerminal() || run.state() == RunState.WAITING_USER) {
            return Optional.empty();
        }
        boolean leaseExpired = run.leaseOwner() != null && run.leaseUntil() != null && !run.leaseUntil().isAfter(now);
        boolean unleasedDue = run.leaseOwner() == null && (run.nextRunAt() == null || !run.nextRunAt().isAfter(now));
        if (!leaseExpired && !unleasedDue) {
            return Optional.empty();
        }
        RunState nextState = run.state() == RunState.QUEUED ? RunState.RUNNING : run.state();
        RunRecord claimed = new RunRecord(
                run.runId(), run.tenantId(), run.ownerId(), run.sessionId(), run.domainId(),
                run.mode(), run.policyVersion(), run.clientRequestId(), run.requestFingerprint(),
                run.parentRunId(), run.goal(), run.stateJson(), run.budgetJson(),
                nextState, run.version() + 1, leaseOwner, leaseUntil,
                run.nextRunAt(), run.deadline(), run.cancelRequested(),
                run.pendingQuestionId(), run.resultJson(), run.createdAt(), now
        );
        runs.put(runId, claimed);
        return Optional.of(claimed);
    }

    @Override
    public synchronized boolean renewLease(String runId, String leaseOwner, long expectedVersion, Instant newLeaseUntil) {
        RunRecord run = runs.get(runId);
        if (run == null || run.version() != expectedVersion || !leaseOwner.equals(run.leaseOwner())) {
            return false;
        }
        RunRecord renewed = new RunRecord(
                run.runId(), run.tenantId(), run.ownerId(), run.sessionId(), run.domainId(),
                run.mode(), run.policyVersion(), run.clientRequestId(), run.requestFingerprint(),
                run.parentRunId(), run.goal(), run.stateJson(), run.budgetJson(),
                run.state(), run.version(), run.leaseOwner(), newLeaseUntil,
                run.nextRunAt(), run.deadline(), run.cancelRequested(),
                run.pendingQuestionId(), run.resultJson(), run.createdAt(), clock.instant()
        );
        runs.put(runId, renewed);
        return true;
    }

    @Override
    public synchronized List<String> findDueOrExpiredRuns(Instant now, int limit) {
        return runs.values().stream()
                .filter(r -> !r.state().isTerminal() && r.state() != RunState.WAITING_USER)
                .filter(r -> {
                    boolean expired = r.leaseOwner() != null && r.leaseUntil() != null && !r.leaseUntil().isAfter(now);
                    boolean unleasedDue = r.leaseOwner() == null && (r.nextRunAt() == null || !r.nextRunAt().isAfter(now));
                    return expired || unleasedDue;
                })
                .sorted(Comparator.comparing(RunRecord::createdAt))
                .limit(limit)
                .map(RunRecord::runId)
                .toList();
    }

    @Override
    public synchronized CommitResult commitTransition(String runId,
                                                      String leaseOwner,
                                                      long expectedVersion,
                                                      RunState nextState,
                                                      String stateJson,
                                                      String budgetJson,
                                                      Instant nextRunAt,
                                                      String pendingQuestionId,
                                                      String resultJson,
                                                      boolean releaseLease,
                                                      List<EventDraft> drafts) {
        RunRecord current = runs.get(runId);
        if (current == null || current.version() != expectedVersion || !leaseOwner.equals(current.leaseOwner())) {
            throw new OptimisticLeaseLostException("Optimistic lease lost for run " + runId);
        }
        Instant now = clock.instant();
        RunRecord updated = new RunRecord(
                current.runId(), current.tenantId(), current.ownerId(), current.sessionId(), current.domainId(),
                current.mode(), current.policyVersion(), current.clientRequestId(), current.requestFingerprint(),
                current.parentRunId(), current.goal(), stateJson, budgetJson,
                nextState, current.version() + 1,
                releaseLease ? null : current.leaseOwner(),
                releaseLease ? null : current.leaseUntil(),
                nextRunAt, current.deadline(), current.cancelRequested(),
                pendingQuestionId, resultJson, current.createdAt(), now
        );
        runs.put(runId, updated);
        List<EventRecord> committed = appendEventsLocked(runId, drafts, now);
        return new CommitResult(updated, committed);
    }

    @Override
    public synchronized CommitResult answerClarification(String runId,
                                                         String expectedQuestionId,
                                                         String nextStateJson,
                                                         Instant nextRunAt,
                                                         List<EventDraft> drafts) {
        RunRecord current = runs.get(runId);
        if (current == null || current.state() != RunState.WAITING_USER) {
            throw new IllegalStateException("Run is not waiting for user clarification: " + runId);
        }
        if (expectedQuestionId != null && !expectedQuestionId.equals(current.pendingQuestionId())) {
            throw new IllegalArgumentException("Clarification questionId mismatch");
        }
        Instant now = clock.instant();
        RunRecord updated = new RunRecord(
                current.runId(), current.tenantId(), current.ownerId(), current.sessionId(), current.domainId(),
                current.mode(), current.policyVersion(), current.clientRequestId(), current.requestFingerprint(),
                current.parentRunId(), current.goal(), nextStateJson, current.budgetJson(),
                RunState.QUEUED, current.version() + 1, null, null,
                nextRunAt, current.deadline(), current.cancelRequested(),
                null, current.resultJson(), current.createdAt(), now
        );
        runs.put(runId, updated);
        List<EventRecord> committed = appendEventsLocked(runId, drafts, now);
        return new CommitResult(updated, committed);
    }

    @Override
    public synchronized CommitResult requestCancel(String runId, Instant now, List<EventDraft> drafts) {
        RunRecord current = runs.get(runId);
        if (current == null) {
            throw new IllegalArgumentException("Run not found: " + runId);
        }
        if (current.state().isTerminal()) {
            return new CommitResult(current, List.of());
        }
        RunRecord updated = new RunRecord(
                current.runId(), current.tenantId(), current.ownerId(), current.sessionId(), current.domainId(),
                current.mode(), current.policyVersion(), current.clientRequestId(), current.requestFingerprint(),
                current.parentRunId(), current.goal(), current.stateJson(), current.budgetJson(),
                RunState.CANCELLED, current.version() + 1, null, null,
                null, current.deadline(), true,
                null, current.resultJson(), current.createdAt(), now
        );
        runs.put(runId, updated);
        List<EventRecord> committed = appendEventsLocked(runId, drafts, now);
        return new CommitResult(updated, committed);
    }

    @Override
    public synchronized StepRecord upsertStep(StepRecord step) {
        steps.computeIfAbsent(step.runId(), k -> new LinkedHashMap<>()).put(step.stepNo(), step);
        return step;
    }

    @Override
    public synchronized List<StepRecord> listSteps(String runId) {
        Map<Integer, StepRecord> map = steps.get(runId);
        return map == null ? List.of() : new ArrayList<>(map.values());
    }

    @Override
    public synchronized void recordModelCall(ModelCallAuditRecord record) {
        String key = record.decisionNo() + ":" + record.callNo() + ":" + record.attempt();
        modelCalls.computeIfAbsent(record.runId(), k -> new LinkedHashMap<>()).putIfAbsent(key, record);
    }

    @Override
    public synchronized List<ModelCallAuditRecord> listModelCalls(String runId) {
        Map<String, ModelCallAuditRecord> map = modelCalls.get(runId);
        return map == null ? List.of() : new ArrayList<>(map.values());
    }

    @Override
    public synchronized List<EventRecord> listEventsAfter(String runId, long afterSeq, int limit) {
        List<EventRecord> list = events.getOrDefault(runId, List.of());
        return list.stream().filter(e -> e.seq() > afterSeq).limit(limit).toList();
    }

    @Override
    public synchronized Optional<RunPollSnapshot> pollSnapshot(String runId, long afterSeq, int eventLimit) {
        RunRecord run = runs.get(runId);
        if (run == null) return Optional.empty();
        List<EventRecord> newEvents = listEventsAfter(runId, afterSeq, eventLimit);
        long lastSeq = eventSeq.getOrDefault(runId, new AtomicLong(0L)).get();
        return Optional.of(new RunPollSnapshot(run, newEvents, lastSeq));
    }

    @Override
    public synchronized void upsertRemoteCancelTicket(RemoteCancelTicket ticket) {
        cancelTickets.put(ticket.ticketId(), ticket);
    }

    @Override
    public synchronized List<RemoteCancelTicket> listPendingRemoteCancels(int limit) {
        return cancelTickets.values().stream()
                .filter(t -> "PENDING".equals(t.status()))
                .limit(limit)
                .toList();
    }

    private List<EventRecord> appendEventsLocked(String runId, List<EventDraft> drafts, Instant ts) {
        if (drafts == null || drafts.isEmpty()) return List.of();
        AtomicLong seqGen = eventSeq.computeIfAbsent(runId, k -> new AtomicLong(0L));
        List<EventRecord> list = events.computeIfAbsent(runId, k -> new ArrayList<>());
        List<EventRecord> added = new ArrayList<>(drafts.size());
        for (EventDraft d : drafts) {
            EventRecord rec = new EventRecord(runId, seqGen.incrementAndGet(), d.eventType(), d.payloadJson(), ts);
            list.add(rec);
            added.add(rec);
        }
        return added;
    }
}
