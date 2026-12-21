package io.dataanaagent.runtime.coordinator;

import io.dataanaagent.spi.storage.RemoteCancelTicket;
import io.dataanaagent.spi.storage.RunRecord;
import io.dataanaagent.spi.storage.RunRepository;
import io.dataanaagent.spi.storage.StepRecord;
import io.dataanaagent.spi.storage.StepState;
import io.dataanaagent.spi.tool.AgentTool;
import io.dataanaagent.spi.tool.ExecutionContext;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Crash-recovery coordinator enforcing safe idempotency semantics:
 * - Orphaned async steps left in {@link StepState#SUBMITTING} are NEVER blindly resubmitted;
 *   they are transitioned to {@link StepState#UNKNOWN} with error code {@code REMOTE_SUBMIT_UNKNOWN};
 * - Read-only synchronous steps left in {@link StepState#PENDING_LOCAL} are flagged as safe to retry;
 * - Durable {@link RemoteCancelTicket}s are retried until confirmed cancelled by the remote tool.
 */
public final class RunRecoveryService {

    public record RecoveryReport(
            List<StepRecord> markedUnknownSteps,
            List<StepRecord> retryableSyncSteps,
            int remoteCancelsConfirmed
    ) {}

    private final RunRepository repository;
    private final Map<String, AgentTool> tools;
    private final Clock clock;

    public RunRecoveryService(RunRepository repository, Map<String, AgentTool> tools, Clock clock) {
        this.repository = repository;
        this.tools = tools == null ? Map.of() : Map.copyOf(tools);
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Inspects steps belonging to a reclaimed run before resuming execution.
     */
    public RecoveryReport reconcileReclaimedRun(RunRecord run) {
        List<StepRecord> steps = repository.listSteps(run.runId());
        List<StepRecord> markedUnknown = new ArrayList<>();
        List<StepRecord> retryableSync = new ArrayList<>();
        Instant now = clock.instant();

        for (StepRecord step : steps) {
            if (step.state() == StepState.SUBMITTING && step.async()) {
                // Never blindly resubmit an uncertain remote submission!
                StepRecord unknown = new StepRecord(
                        step.runId(),
                        step.stepNo(),
                        step.toolName(),
                        step.argsHash(),
                        step.readOnly(),
                        step.async(),
                        StepState.UNKNOWN,
                        step.remoteTicketId(),
                        step.evidenceJson(),
                        "REMOTE_SUBMIT_UNKNOWN",
                        step.createdAt(),
                        now
                );
                repository.upsertStep(unknown);
                markedUnknown.add(unknown);
            } else if (step.state() == StepState.PENDING_LOCAL && !step.async() && step.readOnly()) {
                retryableSync.add(step);
            }
        }
        return new RecoveryReport(markedUnknown, retryableSync, 0);
    }

    /**
     * Retries pending durable remote cancellation tickets.
     */
    public int drainPendingRemoteCancels(ExecutionContext templateContext, int maxBatch) {
        List<RemoteCancelTicket> tickets = repository.listPendingRemoteCancels(maxBatch);
        int confirmed = 0;
        Instant now = clock.instant();
        for (RemoteCancelTicket ticket : tickets) {
            AgentTool tool = tools.get(ticket.toolName());
            if (tool == null) continue;
            boolean ok = false;
            try {
                ok = tool.cancel(templateContext, ticket.remoteTicketId());
            } catch (RuntimeException ignored) {
                // retry on next pass
            }
            RemoteCancelTicket updated = new RemoteCancelTicket(
                    ticket.ticketId(),
                    ticket.runId(),
                    ticket.stepNo(),
                    ticket.toolName(),
                    ticket.remoteTicketId(),
                    ok ? "CONFIRMED" : "PENDING",
                    ticket.attempts() + 1,
                    ticket.createdAt(),
                    now
            );
            repository.upsertRemoteCancelTicket(updated);
            if (ok) confirmed++;
        }
        return confirmed;
    }
}
