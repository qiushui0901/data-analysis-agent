package io.dataanaagent.spi.storage;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Durable storage contract for runs, steps, sequenced events, model call audits, and remote cancel tickets.
 * Implementations must enforce optimistic locking on {@code version}, idempotent run creation with
 * request fingerprint verification, and atomic commit of state updates with sequenced events.
 */
public interface RunRepository {

    record EventDraft(String eventType, String payloadJson) {}

    record CreateResult(RunRecord run, boolean created, List<EventRecord> committedEvents) {}

    record CommitResult(RunRecord run, List<EventRecord> committedEvents) {}

    record RunPollSnapshot(RunRecord run, List<EventRecord> newEvents, long lastSeq) {}

    final class IdempotencyConflictException extends RuntimeException {
        public IdempotencyConflictException(String message) { super(message); }
    }

    final class OptimisticLeaseLostException extends RuntimeException {
        public OptimisticLeaseLostException(String message) { super(message); }
    }

    CreateResult createIdempotent(RunRecord draftRun, List<EventDraft> initialEvents);

    Optional<RunRecord> findRun(String runId);

    Optional<RunRecord> claimLease(String runId, String leaseOwner, Instant now, Instant leaseUntil);

    boolean renewLease(String runId, String leaseOwner, long expectedVersion, Instant newLeaseUntil);

    List<String> findDueOrExpiredRuns(Instant now, int limit);

    CommitResult commitTransition(
            String runId,
            String leaseOwner,
            long expectedVersion,
            RunState nextState,
            String stateJson,
            String budgetJson,
            Instant nextRunAt,
            String pendingQuestionId,
            String resultJson,
            boolean releaseLease,
            List<EventDraft> events
    );

    CommitResult answerClarification(
            String runId,
            String expectedQuestionId,
            String nextStateJson,
            Instant nextRunAt,
            List<EventDraft> events
    );

    CommitResult requestCancel(String runId, Instant now, List<EventDraft> events);

    StepRecord upsertStep(StepRecord step);

    List<StepRecord> listSteps(String runId);

    void recordModelCall(ModelCallAuditRecord record);

    List<ModelCallAuditRecord> listModelCalls(String runId);

    List<EventRecord> listEventsAfter(String runId, long afterSeq, int limit);

    /**
     * Single-query consistent snapshot used by event streaming to avoid redundant multi-table polling.
     */
    Optional<RunPollSnapshot> pollSnapshot(String runId, long afterSeq, int eventLimit);

    void upsertRemoteCancelTicket(RemoteCancelTicket ticket);

    List<RemoteCancelTicket> listPendingRemoteCancels(int limit);
}
