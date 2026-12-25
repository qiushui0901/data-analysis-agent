package io.dataanaagent.runtime.coordinator;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.dataanaagent.core.evidence.EvidenceItem;
import io.dataanaagent.core.evidence.EvidenceReusePolicy;
import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.core.explore.AutonomousExplorer;
import io.dataanaagent.core.explore.ExplorationState;
import io.dataanaagent.core.model.BudgetLedger;
import io.dataanaagent.runtime.session.ConversationManager;
import io.dataanaagent.runtime.state.RunStateMachine;
import io.dataanaagent.runtime.stream.EventStreamService;
import io.dataanaagent.spi.control.BudgetLimits;
import io.dataanaagent.spi.control.BudgetSnapshot;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.domain.DomainContext;
import io.dataanaagent.spi.domain.DomainProvider;
import io.dataanaagent.spi.event.EventEnvelope;
import io.dataanaagent.spi.event.EventPublisher;
import io.dataanaagent.spi.scheduler.SchedulerProvider;
import io.dataanaagent.spi.security.AuthorizationProvider;
import io.dataanaagent.spi.storage.EventRecord;
import io.dataanaagent.spi.storage.RemoteCancelTicket;
import io.dataanaagent.spi.storage.RunRecord;
import io.dataanaagent.spi.storage.RunRepository;
import io.dataanaagent.spi.storage.RunState;
import io.dataanaagent.spi.storage.SessionMemory;
import io.dataanaagent.spi.storage.StepRecord;
import io.dataanaagent.spi.storage.StepState;
import io.dataanaagent.spi.tool.AgentTool;
import io.dataanaagent.spi.tool.ExecutionContext;
import io.dataanaagent.spi.tool.ToolResult;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Durable multi-turn agent runtime orchestrating:
 * - Idempotent run creation with request fingerprint verification;
 * - Multi-turn filter inheritance/editing/reset and verified {@link EvidenceReusePolicy} reuse;
 * - Post-commit event publication and multi-threaded scheduling;
 * - Optimistic lease acquisition, heartbeat renewal, and crash recovery;
 * - Ownership & RBAC authorization on create, execute, clarify, and cancel operations;
 * - Cooperative cancellation with durable remote cancel tickets and lease-loss safety.
 */
public final class AgentRuntime implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public record CreateRunRequest(
            String tenantId,
            String ownerId,
            String sessionId,
            String domainId,
            String goal,
            String mode,
            String clientRequestId,
            String parentRunId,
            Map<String, String> filterOverrides,
            boolean resetSession
    ) {
        public CreateRunRequest {
            tenantId = (tenantId == null || tenantId.isBlank()) ? "default" : tenantId;
            ownerId = (ownerId == null || ownerId.isBlank()) ? "anonymous" : ownerId;
            sessionId = (sessionId == null || sessionId.isBlank()) ? UUID.randomUUID().toString() : sessionId;
            mode = (mode == null || mode.isBlank()) ? "standard" : mode.toLowerCase();
            clientRequestId = (clientRequestId == null || clientRequestId.isBlank())
                    ? UUID.randomUUID().toString() : clientRequestId;
            filterOverrides = filterOverrides == null ? Map.of() : Map.copyOf(filterOverrides);
        }
    }

    public interface RunTraceHook {
        default void onRunCreated(RunRecord run, Map<String, String> inheritedFilters, int reusedEvidenceCount) {}
        default void onSemanticRetrieved(RunRecord run, DomainContext domainContext, List<String> experiences, long durationMs) {}
        default void onDecision(RunRecord run, int turn, io.dataanaagent.core.explore.ExplorationPlanner.Decision decision, long startOffsetMs, long durationMs) {}
        default void onReview(RunRecord run, int turn, String toolName, io.dataanaagent.core.evidence.ResultReviewer.ReviewOutcome outcome, long startOffsetMs, long durationMs) {}
        default void onSqlExecuted(RunRecord run, int turn, int stepNo, String toolName, String sql, boolean repaired, ToolResult result, EvidenceItem evidence, long startOffsetMs, long durationMs) {}
        default void onModelCall(RunRecord run, io.dataanaagent.spi.storage.ModelCallAuditRecord audit) {}
        default void onClarify(RunRecord run, String questionId, String missing, String question, long startOffsetMs) {}
        default void onRunFinished(RunRecord run, StructuredReport report, long totalDurationMs) {}
        default void onError(RunRecord run, String stage, String errorMessage, long startOffsetMs) {}
    }

    private final RunRepository repository;
    private final AutonomousExplorer explorer;
    private final Map<String, DomainProvider> domains;
    private final Map<String, AgentTool> tools;
    private final AuthorizationProvider auth;
    private final ConversationManager conversationManager;
    private final EvidenceReusePolicy evidenceReusePolicy;
    private final EventPublisher eventPublisher;
    private final LeaseManager leaseManager;
    private final RunRecoveryService recoveryService;
    private final Function<ExecutionContext, List<String>> experienceSupplier;
    private final String policyVersion;
    private final Clock clock;
    private final Map<String, CancellationToken> activeTokens = new ConcurrentHashMap<>();
    private volatile SchedulerProvider scheduler;
    private volatile RunTraceHook traceHook;
    private volatile java.util.function.Supplier<String> policyVersionSupplier;

    public AgentRuntime(RunRepository repository,
                        AutonomousExplorer explorer,
                        Map<String, DomainProvider> domains,
                        Map<String, AgentTool> tools,
                        AuthorizationProvider auth,
                        ConversationManager conversationManager,
                        EventPublisher eventPublisher,
                        Duration leaseDuration,
                        Function<ExecutionContext, List<String>> experienceSupplier,
                        String policyVersion,
                        Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.explorer = Objects.requireNonNull(explorer, "explorer");
        this.domains = new ConcurrentHashMap<>(Objects.requireNonNull(domains, "domains"));
        this.tools = tools == null ? Map.of() : Map.copyOf(tools);
        this.auth = auth == null ? AuthorizationProvider.allowAll() : auth;
        this.conversationManager = conversationManager;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.evidenceReusePolicy = new EvidenceReusePolicy(Duration.ofHours(24), this.clock);
        this.eventPublisher = eventPublisher;
        this.leaseManager = new LeaseManager(repository, leaseDuration == null ? Duration.ofSeconds(30) : leaseDuration, this.clock);
        this.recoveryService = new RunRecoveryService(repository, this.tools, this.clock);
        this.experienceSupplier = experienceSupplier;
        this.policyVersion = (policyVersion == null || policyVersion.isBlank()) ? "v0.1" : policyVersion;
    }

    public void attachScheduler(SchedulerProvider scheduler) {
        this.scheduler = scheduler;
    }

    public void registerDomain(DomainProvider provider) {
        domains.put(provider.domainId(), provider);
    }

    public void unregisterDomain(String domainId) {
        if (domainId != null) {
            domains.remove(domainId);
        }
    }

    public boolean hasDomain(String domainId) {
        return domainId != null && domains.containsKey(domainId);
    }

    public void setTraceHook(RunTraceHook traceHook) {
        this.traceHook = traceHook;
    }

    public void setPolicyVersionSupplier(java.util.function.Supplier<String> policyVersionSupplier) {
        this.policyVersionSupplier = policyVersionSupplier;
    }

    public RunRecord createRun(CreateRunRequest req) {
        if (!domains.containsKey(req.domainId())) {
            throw new IllegalArgumentException("Unknown domainId: " + req.domainId());
        }
        if (!auth.isAllowed(req.tenantId(), req.ownerId(), req.domainId(), "run:create", Map.of("mode", req.mode()))) {
            throw new SecurityException("Not authorized to create run in domain " + req.domainId());
        }

        // Capture prior run ID & question before reset/inheritance resolution
        String candidateParentRunId = req.parentRunId();
        String priorGoal = null;
        if (!req.resetSession() && conversationManager != null) {
            Optional<SessionMemory> priorMem = conversationManager.loadActive(req.tenantId(), req.ownerId(), req.sessionId());
            if (priorMem.isPresent() && req.domainId().equals(priorMem.get().domainId())) {
                if (candidateParentRunId == null || candidateParentRunId.isBlank()) {
                    candidateParentRunId = priorMem.get().lastRunId();
                }
                priorGoal = priorMem.get().lastGoal();
            }
        }

        Map<String, String> resolvedFilters = conversationManager != null
                ? conversationManager.resolveInheritedFilters(
                req.tenantId(), req.ownerId(), req.sessionId(), req.domainId(), req.filterOverrides(), req.resetSession())
                : req.filterOverrides();

        BudgetLimits limits = budgetForMode(req.mode());
        ExplorationState initState = new ExplorationState();
        initState.tenantId = req.tenantId();
        initState.domainId = req.domainId();
        initState.originalQuestion = req.goal();
        initState.priorQuestion = priorGoal;
        initState.activeFilters = new LinkedHashMap<>(resolvedFilters);
        extractQuestionFilterHints(req.goal(), initState.activeFilters);
        initState.status = RunState.QUEUED.name();
        initState.maxTurns = limits.maxTurns();
        initState.maxToolExecutions = limits.maxToolExecutions();
        initState.maxRemoteSubmissions = limits.maxRemoteSubmissions();

        // Opt-in safe evidence reuse from a preceding COMPLETED run in the same tenant/owner/session/domain
        if (!req.resetSession() && candidateParentRunId != null && !candidateParentRunId.isBlank()) {
            tryReuseParentEvidence(req, candidateParentRunId, initState);
        }

        BudgetSnapshot initBudget = new BudgetSnapshot(
                limits.maxModelCalls(), limits.maxTokens(), limits.timeoutMs(), java.math.BigDecimal.ZERO, 0);

        Instant now = clock.instant();
        String runId = "run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String fingerprint = fingerprint(req);
        String activePolicy = policyVersionSupplier != null ? policyVersionSupplier.get() : policyVersion;

        RunRecord draft = new RunRecord(
                runId,
                req.tenantId(),
                req.ownerId(),
                req.sessionId(),
                req.domainId(),
                req.mode(),
                activePolicy,
                req.clientRequestId(),
                fingerprint,
                candidateParentRunId,
                req.goal(),
                writeJson(initState),
                writeJson(initBudget),
                RunState.QUEUED,
                0L,
                null,
                null,
                now,
                now.plusMillis(limits.timeoutMs()),
                false,
                null,
                null,
                now,
                now
        );

        RunRepository.EventDraft statusEvent = new RunRepository.EventDraft(
                "status", writeJson(Map.of("state", "QUEUED", "domainId", req.domainId())));

        RunRepository.CreateResult outcome = repository.createIdempotent(draft, List.of(statusEvent));

        // Publish and schedule strictly AFTER durable commit
        if (outcome.created()) {
            if (traceHook != null) {
                try {
                    traceHook.onRunCreated(outcome.run(), initState.activeFilters, initState.evidence.size());
                } catch (RuntimeException ignored) {
                    // Never block run creation on telemetry
                }
            }
            publishCommitted(outcome.run().runId(), outcome.committedEvents());
            if (scheduler != null) {
                scheduler.trigger(outcome.run().runId());
            }
        }
        return outcome.run();
    }

    private void tryReuseParentEvidence(CreateRunRequest req, String parentRunId, ExplorationState initState) {
        Optional<RunRecord> parentOpt = repository.findRun(parentRunId);
        if (parentOpt.isEmpty()) return;
        RunRecord parent = parentOpt.get();
        if (parent.state() != RunState.COMPLETED) return;
        if (!req.tenantId().equals(parent.tenantId())
                || !req.ownerId().equals(parent.ownerId())
                || !req.sessionId().equals(parent.sessionId())
                || !req.domainId().equals(parent.domainId())) {
            return;
        }
        ExplorationState parentState = readJson(parent.stateJson(), ExplorationState.class);
        Boolean explicitFollowUp = req.parentRunId() != null && !req.parentRunId().isBlank() ? Boolean.TRUE : null;
        List<EvidenceItem> reusable = evidenceReusePolicy.selectReusable(
                req.tenantId(), req.ownerId(), req.domainId(),
                parent.runId(), parent.goal(), req.goal(), explicitFollowUp,
                parentState.evidence, auth);
        if (!reusable.isEmpty()) {
            DomainProvider dp = domains.get(req.domainId());
            Set<String> protectedCols = dp == null
                    ? Set.of() : AutonomousExplorer.protectedColumns(dp.loadContext(req.tenantId(), req.domainId()));
            for (EvidenceItem item : reusable) {
                initState.addEvidence(item, protectedCols);
                initState.trace.add("REUSED_EVIDENCE: " + item.reusedFromEvidenceId() + " from " + parent.runId());
            }
        }
    }

    public Optional<RunRecord> findRun(String runId) {
        return repository.findRun(runId);
    }

    public RunRecord answerClarification(String runId,
                                         String tenantId,
                                         String ownerId,
                                         String questionId,
                                         String answer) {
        RunRecord current = repository.findRun(runId)
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));
        enforceOwnershipAndPermission(current, tenantId, ownerId, "run:answer");
        RunStateMachine.assertTransition(current.state(), RunState.QUEUED);

        ExplorationState state = readJson(current.stateJson(), ExplorationState.class);
        state.clarifiedNote = (state.clarifiedNote == null || state.clarifiedNote.isBlank())
                ? answer.trim() : state.clarifiedNote + "; " + answer.trim();
        state.status = RunState.QUEUED.name();
        state.pendingQuestionId = null;
        state.clarifyMissing = null;
        state.clarifyQuestion = null;
        state.trace.add("USER_CLARIFY: " + answer.trim());

        RunRepository.EventDraft resumed = new RunRepository.EventDraft(
                "status", writeJson(Map.of("state", "QUEUED", "message", "Clarification received")));

        RunRepository.CommitResult committed = repository.answerClarification(
                runId, questionId, writeJson(state), clock.instant(), List.of(resumed));

        publishCommitted(runId, committed.committedEvents());
        if (scheduler != null) {
            scheduler.trigger(runId);
        }
        return committed.run();
    }

    public RunRecord cancelRun(String runId, String tenantId, String ownerId) {
        RunRecord current = repository.findRun(runId)
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));
        enforceOwnershipAndPermission(current, tenantId, ownerId, "run:cancel");

        CancellationToken active = activeTokens.get(runId);
        if (active != null) {
            active.cancel("USER_CANCELLED");
        }
        if (current.state().isTerminal()) {
            return current;
        }

        persistPendingRemoteCancelTickets(runId, clock.instant());

        RunRepository.EventDraft done = new RunRepository.EventDraft(
                "done", writeJson(Map.of("state", "CANCELLED", "reason", "USER_CANCELLED")));
        RunRepository.CommitResult committed = repository.requestCancel(runId, clock.instant(), List.of(done));
        publishCommitted(runId, committed.committedEvents());
        return committed.run();
    }

    private void enforceOwnershipAndPermission(RunRecord run, String tenantId, String ownerId, String permission) {
        if (tenantId == null || ownerId == null
                || !tenantId.equals(run.tenantId()) || !ownerId.equals(run.ownerId())) {
            throw new SecurityException("Caller (" + tenantId + "/" + ownerId + ") does not own run " + run.runId());
        }
        if (!auth.isAllowed(tenantId, ownerId, run.domainId(), permission, Map.of("runId", run.runId()))) {
            throw new SecurityException("Not authorized for " + permission + " on run " + run.runId());
        }
    }

    private void persistPendingRemoteCancelTickets(String runId, Instant now) {
        List<StepRecord> steps = repository.listSteps(runId);
        for (StepRecord step : steps) {
            if (step.async() && step.remoteTicketId() != null && !step.remoteTicketId().isBlank()
                    && (step.state() == StepState.PENDING_REMOTE || step.state() == StepState.SUBMITTING)) {
                repository.upsertRemoteCancelTicket(new RemoteCancelTicket(
                        "rc_" + UUID.randomUUID().toString().substring(0, 12),
                        runId, step.stepNo(), step.toolName(), step.remoteTicketId(),
                        "PENDING", 0, now, now));
            }
        }
    }

    /**
     * Advances a run by exactly one lease-protected step.
     */
    public Optional<RunRecord> advanceOnce(String runId, String workerId) {
        Instant now = clock.instant();
        Optional<RunRecord> claimedOpt = repository.claimLease(runId, workerId, now, leaseManager.computeLeaseUntil());
        if (claimedOpt.isEmpty()) {
            return Optional.empty();
        }
        RunRecord run = claimedOpt.get();
        if (run.state().isTerminal()) {
            return Optional.of(run);
        }

        // Crash recovery check on reclaimed steps
        RunRecoveryService.RecoveryReport recovery = recoveryService.reconcileReclaimedRun(run);

        DomainProvider provider = domains.get(run.domainId());
        DomainContext domainCtx = provider.loadContext(run.tenantId(), run.domainId());
        Set<String> protectedCols = AutonomousExplorer.protectedColumns(domainCtx);

        ExplorationState state = readJson(run.stateJson(), ExplorationState.class);
        state.tenantId = run.tenantId();
        state.rebuildTemplatesFromEvidence(protectedCols);
        BudgetSnapshot budgetSnap = readJson(run.budgetJson(), BudgetSnapshot.class);
        BudgetLedger budget = BudgetLedger.restore(budgetSnap,
                run.clientRequestId() != null && run.clientRequestId().startsWith("t-")
                        ? java.math.BigDecimal.ONE : null);

        if (!recovery.markedUnknownSteps().isEmpty()) {
            for (StepRecord unknown : recovery.markedUnknownSteps()) {
                state.dataGaps.add("Recovered uncertain remote step #" + unknown.stepNo()
                        + " (" + unknown.toolName() + ") as UNKNOWN; not resubmitted.");
            }
            if (run.state() == RunState.WAITING_TOOL) {
                state.pendingAsyncTool = null;
                state.pendingAsyncTicketId = null;
                state.status = RunState.RUNNING.name();
            }
        }
        if (!recovery.retryableSyncSteps().isEmpty()) {
            for (StepRecord retryable : recovery.retryableSyncSteps()) {
                state.trace.add("RECOVERED_RETRYABLE_SYNC_STEP: #" + retryable.stepNo() + " (" + retryable.toolName() + ")");
            }
        }

        CancellationToken cancelToken = new CancellationToken();
        activeTokens.put(runId, cancelToken);
        List<RunRepository.EventDraft> events = new ArrayList<>();
        Map<Integer, StepRecord> stepCache = new ConcurrentHashMap<>();
        for (StepRecord existing : repository.listSteps(runId)) {
            stepCache.put(existing.stepNo(), existing);
        }
        AtomicInteger stepCounter = new AtomicInteger(stepCache.size());

        try (AutoCloseable heartbeat = leaseManager.startHeartbeat(runId, workerId, run.version(), cancelToken)) {
            if (run.cancelRequested()) {
                cancelToken.cancel("USER_CANCELLED");
            }
            if (!auth.isAllowed(run.tenantId(), run.ownerId(), run.domainId(), "run:execute", Map.of())) {
                state.status = RunState.FAILED.name();
                state.stopReason = "AUTHORIZATION_REVOKED";
                RunRepository.CommitResult c = commitStep(run, workerId, state, budget, events, true);
                publishCommitted(run.runId(), c.committedEvents());
                return Optional.of(c.run());
            }

            Map<String, Object> attrs = new LinkedHashMap<>();
            if (state.activeFilters != null && !state.activeFilters.isEmpty()) {
                attrs.put("activeFilters", Map.copyOf(state.activeFilters));
            }
            ExecutionContext execCtx = new ExecutionContext(
                    run.runId(), run.tenantId(), run.ownerId(), run.sessionId(),
                    run.domainId(), domainCtx, cancelToken, budget.snapshot(), attrs
            );
            long retrieveStart = clock.millis();
            List<String> experiences = experienceSupplier == null ? List.of() : experienceSupplier.apply(execCtx);
            long retrieveMs = Math.max(0L, clock.millis() - retrieveStart);
            if (state.turns == 0 && traceHook != null) {
                try {
                    traceHook.onSemanticRetrieved(run, domainCtx, experiences, retrieveMs);
                } catch (RuntimeException ignored) {}
            }

            long runCreatedMs = run.createdAt() != null ? run.createdAt().toEpochMilli() : clock.millis();
            long[] turnStartMs = {clock.millis()};
            long[] toolStartMs = {clock.millis()};
            io.dataanaagent.core.model.ModelCallContext.ModelCallObserver modelObserver = audit -> {
                repository.recordModelCall(audit);
                if (traceHook != null) {
                    try { traceHook.onModelCall(run, audit); } catch (RuntimeException ignored) {}
                }
            };

            AutonomousExplorer.Callbacks callbacks = new AutonomousExplorer.Callbacks() {
                @Override
                public void onPlan(List<String> plan) {
                    events.add(new RunRepository.EventDraft("plan", writeJson(Map.of("steps", plan))));
                }

                @Override
                public void onProgress(String message) {
                    turnStartMs[0] = clock.millis();
                    events.add(new RunRepository.EventDraft("status", writeJson(Map.of("message", message))));
                }

                @Override
                public void onDecision(int turn, io.dataanaagent.core.explore.ExplorationPlanner.Decision decision) {
                    if (traceHook != null) {
                        long nowMs = clock.millis();
                        try {
                            traceHook.onDecision(run, turn, decision,
                                    Math.max(0L, turnStartMs[0] - runCreatedMs),
                                    Math.max(1L, nowMs - turnStartMs[0]));
                        } catch (RuntimeException ignored) {}
                    }
                }

                @Override
                public void onReview(int turn, String toolName, io.dataanaagent.core.evidence.ResultReviewer.ReviewOutcome outcome) {
                    if (traceHook != null) {
                        long nowMs = clock.millis();
                        try {
                            traceHook.onReview(run, turn, toolName, outcome,
                                    Math.max(0L, nowMs - runCreatedMs), 1L);
                        } catch (RuntimeException ignored) {}
                    }
                }

                @Override
                public void onSqlExecuted(int turn, int stepNo, String toolName, String sql, boolean repaired, ToolResult result, EvidenceItem evidence) {
                    extractSqlFilterHints(sql, state.activeFilters);
                    if (traceHook != null) {
                        long nowMs = clock.millis();
                        try {
                            traceHook.onSqlExecuted(run, turn, stepNo, toolName, sql, repaired, result, evidence,
                                    Math.max(0L, toolStartMs[0] - runCreatedMs),
                                    Math.max(1L, nowMs - toolStartMs[0]));
                        } catch (RuntimeException ignored) {}
                    }
                }

                @Override
                public int onToolStart(String toolName, String purpose, Map<String, Object> args, boolean async, boolean readOnly) {
                    toolStartMs[0] = clock.millis();
                    int stepNo = stepCounter.incrementAndGet();
                    Instant ts = clock.instant();
                    StepRecord started = new StepRecord(
                            runId, stepNo, toolName, sha256(writeJson(args)), readOnly, async,
                            async ? StepState.SUBMITTING : StepState.PENDING_LOCAL,
                            null, null, null, ts, ts
                    );
                    stepCache.put(stepNo, started);
                    repository.upsertStep(started);
                    events.add(new RunRepository.EventDraft("tool_started",
                            writeJson(Map.of("stepNo", stepNo, "tool", toolName, "purpose", purpose == null ? "" : purpose))));
                    return stepNo;
                }

                @Override
                public void onToolSubmitted(int stepNo, String toolName, String remoteTicketId) {
                    Instant ts = clock.instant();
                    StepRecord prev = stepCache.get(stepNo);
                    StepRecord submitted = new StepRecord(
                            runId, stepNo, toolName,
                            prev != null ? prev.argsHash() : "",
                            prev == null || prev.readOnly(),
                            prev == null || prev.async(),
                            StepState.PENDING_REMOTE, remoteTicketId, null, null,
                            prev != null ? prev.createdAt() : ts, ts
                    );
                    stepCache.put(stepNo, submitted);
                    repository.upsertStep(submitted);
                    events.add(new RunRepository.EventDraft("waiting_tool",
                            writeJson(Map.of("stepNo", stepNo, "tool", toolName, "ticketId", remoteTicketId))));
                }

                @Override
                public void onToolDone(int stepNo, String toolName, ToolResult result, EvidenceItem evidence) {
                    Instant ts = clock.instant();
                    StepRecord prev = stepCache.get(stepNo);
                    StepState st = switch (result.status()) {
                        case READY -> StepState.READY;
                        case EMPTY -> StepState.EMPTY;
                        case FAILED -> StepState.FAILED;
                        case PENDING -> StepState.PENDING_REMOTE;
                    };
                    StepRecord done = new StepRecord(
                            runId, stepNo, toolName,
                            prev != null ? prev.argsHash() : "",
                            prev == null || prev.readOnly(),
                            prev != null && prev.async(),
                            st,
                            result.remoteTicketId() != null ? result.remoteTicketId() : (prev != null ? prev.remoteTicketId() : null),
                            evidence == null ? null : writeJson(evidence),
                            result.errorCode(),
                            prev != null ? prev.createdAt() : ts, ts
                    );
                    stepCache.put(stepNo, done);
                    repository.upsertStep(done);
                    events.add(new RunRepository.EventDraft("tool_finished",
                            writeJson(Map.of("stepNo", stepNo, "tool", toolName, "status", result.status().name()))));
                }

                @Override
                public void onClarify(String questionId, String missing, String question) {
                    if (traceHook != null) {
                        try {
                            traceHook.onClarify(run, questionId, missing, question,
                                    Math.max(0L, clock.millis() - runCreatedMs));
                        } catch (RuntimeException ignored) {}
                    }
                    events.add(new RunRepository.EventDraft("clarify",
                            writeJson(Map.of("questionId", questionId, "missing", missing, "question", question))));
                }
            };

            if (run.state() == RunState.WAITING_TOOL) {
                if (state.parallelSyncTool != null && !state.parallelSyncTool.isBlank()) {
                    explorer.runAlongsideAsyncTool(execCtx, state, budget, modelObserver, callbacks);
                }
                explorer.pollPendingAsyncTool(execCtx, state, callbacks);
            } else {
                explorer.advanceOneStep(execCtx, state, experiences, budget, modelObserver, callbacks);
            }

            RunRepository.CommitResult commitOutcome = commitStep(run, workerId, state, budget, events, true);
            RunRecord committed = commitOutcome.run();
            publishCommitted(run.runId(), commitOutcome.committedEvents());

            if (scheduler != null && (committed.state() == RunState.RUNNING
                    || (committed.state() == RunState.WAITING_TOOL && state.parallelSyncTool != null))) {
                scheduler.trigger(runId);
            }
            return Optional.of(committed);
        } catch (RunRepository.OptimisticLeaseLostException lost) {
            return Optional.empty();
        } catch (CancellationToken.CancelledException cancelled) {
            // If cancellation was triggered by LEASE_LOST, NEVER overwrite the new lease holder's run to CANCELLED!
            if ("LEASE_LOST".equals(cancelled.getMessage())) {
                return Optional.empty();
            }
            persistPendingRemoteCancelTickets(runId, clock.instant());
            state.status = RunState.CANCELLED.name();
            state.stopReason = cancelled.getMessage();
            try {
                RunRepository.CommitResult c = commitStep(run, workerId, state, budget, events, true);
                publishCommitted(run.runId(), c.committedEvents());
                return Optional.of(c.run());
            } catch (RunRepository.OptimisticLeaseLostException lost) {
                return Optional.empty();
            }
        } catch (Exception ex) {
            state.status = state.evidence.isEmpty() ? RunState.FAILED.name() : RunState.PARTIAL.name();
            state.stopReason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            if (traceHook != null) {
                long offset = run.createdAt() != null ? Math.max(0L, clock.millis() - run.createdAt().toEpochMilli()) : 0L;
                try { traceHook.onError(run, "ADVANCE", state.stopReason, offset); } catch (RuntimeException ignored) {}
            }
            try {
                RunRepository.CommitResult c = commitStep(run, workerId, state, budget, events, true);
                publishCommitted(run.runId(), c.committedEvents());
                return Optional.of(c.run());
            } catch (RunRepository.OptimisticLeaseLostException lost) {
                return Optional.empty();
            }
        } finally {
            activeTokens.remove(runId);
        }
    }

    /**
     * Convenience synchronous driver for CLI demos and deterministic tests.
     */
    public RunRecord runToTerminalOrWait(String runId, String workerId, int maxSteps) {
        RunRecord latest = repository.findRun(runId)
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));
        int guard = 0;
        while (!latest.state().isTerminal() && latest.state() != RunState.WAITING_USER && guard++ < maxSteps) {
            Optional<RunRecord> next = advanceOnce(runId, workerId);
            if (next.isEmpty()) break;
            latest = next.get();
        }
        return latest;
    }

    public StructuredReport extractReport(RunRecord run) {
        if (run.resultJson() == null || run.resultJson().isBlank()) return null;
        return readJson(run.resultJson(), StructuredReport.class);
    }

    private RunRepository.CommitResult commitStep(RunRecord currentRun,
                                                  String workerId,
                                                  ExplorationState state,
                                                  BudgetLedger budget,
                                                  List<RunRepository.EventDraft> events,
                                                  boolean releaseLease) {
        RunState nextState = RunState.valueOf(state.status);
        RunState effectiveFrom = currentRun.state() == RunState.QUEUED ? RunState.RUNNING : currentRun.state();
        RunStateMachine.assertTransition(effectiveFrom, nextState);

        String resultJson = currentRun.resultJson();
        if (nextState.isTerminal()) {
            StructuredReport report = explorer.buildReport(currentRun.runId(), state);
            resultJson = writeJson(report);
            events.add(new RunRepository.EventDraft("result", resultJson));
            events.add(new RunRepository.EventDraft("done", writeJson(Map.of(
                    "state", nextState.name(),
                    "stopReason", state.stopReason == null ? "" : state.stopReason
            ))));

            if (nextState == RunState.COMPLETED && conversationManager != null) {
                List<SessionMemory.EvidenceRef> refs = state.evidence.stream()
                        .map(e -> new SessionMemory.EvidenceRef(
                                currentRun.runId(), e.id(), currentRun.domainId(),
                                e.toolName(), e.title(), e.requiredPermissions(), e.scope(), e.collectedAt()))
                        .toList();
                Set<String> metrics = new LinkedHashSet<>(state.confirmedMetrics);
                for (StructuredReport.KpiCard kpi : report.kpis()) {
                    if (kpi.label() != null && !kpi.label().isBlank()) metrics.add(kpi.label());
                }
                conversationManager.recordTurn(
                        currentRun.tenantId(), currentRun.ownerId(), currentRun.sessionId(),
                        currentRun.domainId(), currentRun.runId(), currentRun.goal(),
                        state.activeFilters, List.copyOf(metrics), refs);
            }
            if (traceHook != null) {
                long totalMs = currentRun.createdAt() != null
                        ? Math.max(1L, clock.millis() - currentRun.createdAt().toEpochMilli()) : 1L;
                try { traceHook.onRunFinished(currentRun, report, totalMs); } catch (RuntimeException ignored) {}
            }
        }

        Instant nextRunAt = nextState == RunState.WAITING_TOOL
                ? (state.parallelSyncTool != null ? clock.instant() : clock.instant().plusMillis(300L))
                : (nextState == RunState.RUNNING ? clock.instant() : null);

        return repository.commitTransition(
                currentRun.runId(),
                workerId,
                currentRun.version(),
                nextState,
                writeJson(state),
                writeJson(budget.snapshot()),
                nextRunAt,
                state.pendingQuestionId,
                resultJson,
                releaseLease,
                events
        );
    }

    private void publishCommitted(String runId, List<EventRecord> records) {
        if (eventPublisher == null || records == null || records.isEmpty()) return;
        List<EventEnvelope> envelopes = records.stream().map(EventStreamService::toEnvelope).toList();
        eventPublisher.publish(runId, envelopes);
    }

    private static void extractQuestionFilterHints(String goal, Map<String, String> filters) {
        if (goal == null || goal.isBlank()) return;
        String lower = goal.toLowerCase();
        if (lower.contains("最近7天") || lower.contains("最近七天") || lower.contains("近7天") || lower.contains("last 7 days")) {
            filters.put("timeWindow", "last_7_days");
        } else if (lower.contains("最近30天") || lower.contains("近30天") || lower.contains("last 30 days")) {
            filters.put("timeWindow", "last_30_days");
        } else if (lower.contains("昨天") || lower.contains("前一天")) {
            filters.put("timeWindow", "previous_day_compare");
        }
        var betweenDates = java.util.regex.Pattern.compile("(20\\d{2}-\\d{2}-\\d{2})\\s*(?:到|至|~|-|and|to)\\s*(20\\d{2}-\\d{2}-\\d{2})").matcher(goal);
        if (betweenDates.find()) {
            filters.put("dateRange", betweenDates.group(1) + ".." + betweenDates.group(2));
        }
    }

    private static void extractSqlFilterHints(String sql, Map<String, String> filters) {
        if (sql == null || sql.isBlank() || filters == null) return;
        var between = java.util.regex.Pattern.compile("(?i)between\\s+'(20\\d{2}-\\d{2}-\\d{2})'\\s+and\\s+'(20\\d{2}-\\d{2}-\\d{2})'").matcher(sql);
        if (between.find()) {
            filters.put("dateRange", between.group(1) + ".." + between.group(2));
        }
        var dimFilter = java.util.regex.Pattern.compile("(?i)\\b(channel|category|region|plan_tier|country|source)\\s*=\\s*'([^']{1,64})'").matcher(sql);
        while (dimFilter.find()) {
            filters.put(dimFilter.group(1).toLowerCase(), dimFilter.group(2));
        }
    }

    private static BudgetLimits budgetForMode(String mode) {
        return switch (mode) {
            case "quick" -> BudgetLimits.quick();
            case "deep" -> BudgetLimits.deep();
            default -> BudgetLimits.standard();
        };
    }

    private static String fingerprint(CreateRunRequest req) {
        return sha256(req.domainId() + "|" + req.mode() + "|" + req.goal() + "|"
                + Objects.toString(req.parentRunId(), ""));
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String writeJson(Object obj) {
        try {
            return JSON.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialization failed", e);
        }
    }

    private static <T> T readJson(String json, Class<T> type) {
        try {
            return JSON.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalStateException("JSON deserialization failed for " + type.getSimpleName(), e);
        }
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.close();
        }
        leaseManager.close();
    }
}
