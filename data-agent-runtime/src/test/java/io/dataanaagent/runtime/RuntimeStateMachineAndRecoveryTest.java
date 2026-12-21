package io.dataanaagent.runtime;

import io.dataanaagent.runtime.coordinator.RunRecoveryService;
import io.dataanaagent.runtime.coordinator.RunScheduler;
import io.dataanaagent.runtime.state.RunStateMachine;
import io.dataanaagent.spi.storage.EventRecord;
import io.dataanaagent.spi.storage.ModelCallAuditRecord;
import io.dataanaagent.spi.storage.RemoteCancelTicket;
import io.dataanaagent.spi.storage.RunRecord;
import io.dataanaagent.spi.storage.RunRepository;
import io.dataanaagent.spi.storage.RunState;
import io.dataanaagent.spi.storage.StepRecord;
import io.dataanaagent.spi.storage.StepState;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeStateMachineAndRecoveryTest {

    @Test
    void enforcesStrictEightStateTransitions() {
        assertTrue(RunStateMachine.canTransition(RunState.QUEUED, RunState.RUNNING));
        assertTrue(RunStateMachine.canTransition(RunState.RUNNING, RunState.WAITING_TOOL));
        assertTrue(RunStateMachine.canTransition(RunState.WAITING_TOOL, RunState.RUNNING));
        assertTrue(RunStateMachine.canTransition(RunState.RUNNING, RunState.WAITING_USER));
        assertTrue(RunStateMachine.canTransition(RunState.WAITING_USER, RunState.QUEUED));
        assertTrue(RunStateMachine.canTransition(RunState.RUNNING, RunState.COMPLETED));

        // Illegal transitions MUST throw
        assertThrows(RunStateMachine.IllegalStateTransitionException.class,
                () -> RunStateMachine.assertTransition(RunState.QUEUED, RunState.COMPLETED));
        assertThrows(RunStateMachine.IllegalStateTransitionException.class,
                () -> RunStateMachine.assertTransition(RunState.COMPLETED, RunState.RUNNING));
        assertThrows(RunStateMachine.IllegalStateTransitionException.class,
                () -> RunStateMachine.assertTransition(RunState.WAITING_USER, RunState.WAITING_TOOL));
        assertThrows(RunStateMachine.IllegalStateTransitionException.class,
                () -> RunStateMachine.assertTransition(RunState.CANCELLED, RunState.QUEUED));
    }

    @Test
    void recoveryMarksSubmittingAsyncStepAsUnknownAndRetriesReadOnlySyncStep() {
        SimpleRepo repo = new SimpleRepo();
        Instant now = Instant.now();
        RunRecord run = new RunRecord("run-rec", "t1", "u1", "s1", "demo", "standard", "v1",
                "req-1", "fp-1", null, "goal", "{}", "{}", RunState.RUNNING, 1L,
                "worker-2", now.plusSeconds(30), now, now.plusSeconds(300), false, null, null, now, now);
        repo.upsertStep(new StepRecord("run-rec", 1, "sql.async", "h1", true, true,
                StepState.SUBMITTING, null, null, null, now, now));
        repo.upsertStep(new StepRecord("run-rec", 2, "sql.sync", "h2", true, false,
                StepState.PENDING_LOCAL, null, null, null, now, now));

        RunRecoveryService recovery = new RunRecoveryService(repo, Map.of(), Clock.systemUTC());
        RunRecoveryService.RecoveryReport report = recovery.reconcileReclaimedRun(run);

        assertEquals(1, report.markedUnknownSteps().size());
        assertEquals(StepState.UNKNOWN, report.markedUnknownSteps().get(0).state());
        assertEquals("REMOTE_SUBMIT_UNKNOWN", report.markedUnknownSteps().get(0).errorCode());

        assertEquals(1, report.retryableSyncSteps().size());
        assertEquals(2, report.retryableSyncSteps().get(0).stepNo());

        // Persisted step #1 must now be UNKNOWN (never blindly resubmitted!)
        assertEquals(StepState.UNKNOWN, repo.listSteps("run-rec").get(0).state());
    }

    @Test
    void multiThreadedSchedulerRunsMultipleRunsConcurrentlyWithoutSingleThreadStarvation() throws Exception {
        SimpleRepo repo = new SimpleRepo();
        CountDownLatch bothRunning = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger concurrentObserved = new AtomicInteger(0);

        try (RunScheduler scheduler = new RunScheduler(repo, (runId, worker) -> {
            bothRunning.countDown();
            try {
                if (bothRunning.await(2, TimeUnit.SECONDS)) {
                    concurrentObserved.incrementAndGet();
                }
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {}
        }, "node-1", 4, 500L, Clock.systemUTC())) {
            assertTrue(scheduler.workerThreads() >= 2);
            scheduler.trigger("run-a");
            scheduler.trigger("run-b");
            assertTrue(bothRunning.await(2, TimeUnit.SECONDS),
                    "Multi-threaded scheduler must run 2 independent runs concurrently");
            release.countDown();
        }
    }

    static final class SimpleRepo implements RunRepository {
        final Map<String, RunRecord> runs = new ConcurrentHashMap<>();
        final Map<String, Map<Integer, StepRecord>> steps = new ConcurrentHashMap<>();
        final Map<String, List<EventRecord>> events = new ConcurrentHashMap<>();
        final AtomicInteger pollCount = new AtomicInteger(0);

        @Override public CreateResult createIdempotent(RunRecord draftRun, List<EventDraft> initialEvents) {
            runs.put(draftRun.runId(), draftRun);
            return new CreateResult(draftRun, true, List.of());
        }
        @Override public Optional<RunRecord> findRun(String runId) { return Optional.ofNullable(runs.get(runId)); }
        @Override public Optional<RunRecord> claimLease(String runId, String leaseOwner, Instant now, Instant leaseUntil) { return Optional.empty(); }
        @Override public boolean renewLease(String runId, String leaseOwner, long expectedVersion, Instant newLeaseUntil) { return true; }
        @Override public List<String> findDueOrExpiredRuns(Instant now, int limit) { return List.of(); }
        @Override public CommitResult commitTransition(String runId, String leaseOwner, long expectedVersion, RunState nextState,
                                                       String stateJson, String budgetJson, Instant nextRunAt, String pendingQuestionId,
                                                       String resultJson, boolean releaseLease, List<EventDraft> events) { return null; }
        @Override public CommitResult answerClarification(String runId, String expectedQuestionId, String nextStateJson, Instant nextRunAt, List<EventDraft> events) { return null; }
        @Override public CommitResult requestCancel(String runId, Instant now, List<EventDraft> events) { return null; }
        @Override public StepRecord upsertStep(StepRecord step) {
            steps.computeIfAbsent(step.runId(), k -> new LinkedHashMap<>()).put(step.stepNo(), step);
            return step;
        }
        @Override public List<StepRecord> listSteps(String runId) {
            return new ArrayList<>(steps.getOrDefault(runId, Map.of()).values());
        }
        @Override public void recordModelCall(ModelCallAuditRecord record) {}
        @Override public List<ModelCallAuditRecord> listModelCalls(String runId) { return List.of(); }
        @Override public List<EventRecord> listEventsAfter(String runId, long afterSeq, int limit) {
            return events.getOrDefault(runId, List.of()).stream().filter(e -> e.seq() > afterSeq).limit(limit).toList();
        }
        @Override public Optional<RunPollSnapshot> pollSnapshot(String runId, long afterSeq, int eventLimit) {
            pollCount.incrementAndGet();
            RunRecord run = runs.get(runId);
            if (run == null) return Optional.empty();
            List<EventRecord> evs = listEventsAfter(runId, afterSeq, eventLimit);
            long last = events.getOrDefault(runId, List.of()).stream().mapToLong(EventRecord::seq).max().orElse(0L);
            return Optional.of(new RunPollSnapshot(run, evs, last));
        }
        @Override public void upsertRemoteCancelTicket(RemoteCancelTicket ticket) {}
        @Override public List<RemoteCancelTicket> listPendingRemoteCancels(int limit) { return List.of(); }
    }
}
