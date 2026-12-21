package io.dataanaagent.core.explore;

import io.dataanaagent.core.evidence.EvidenceItem;
import io.dataanaagent.core.evidence.ResultReviewer;
import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.core.evidence.StructuredReportBuilder;
import io.dataanaagent.core.model.BudgetLedger;
import io.dataanaagent.core.model.ModelCallContext;
import io.dataanaagent.core.sql.ControlledSqlExecutor;
import io.dataanaagent.core.sql.QueryTemplate;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.domain.DomainContext;
import io.dataanaagent.spi.security.AuthorizationProvider;
import io.dataanaagent.spi.tool.AgentTool;
import io.dataanaagent.spi.tool.ExecutionContext;
import io.dataanaagent.spi.tool.ToolDefinition;
import io.dataanaagent.spi.tool.ToolRequest;
import io.dataanaagent.spi.tool.ToolResult;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Domain-agnostic autonomous exploration engine:
 * - Iterative planning/replanning via {@link ExplorationPlanner};
 * - Controlled SQL safety validation + single {@code SQL_REPAIR} + {@link QueryTemplate} reuse;
 * - Cross-model independent pre-execution review via {@link ResultReviewer};
 * - Domain-agnostic parallel overlap execution ({@link #runAlongsideAsyncTool}) so an independent
 *   synchronous read-only tool runs while a long asynchronous tool ticket executes remotely;
 * - Cooperative {@link CancellationToken} enforcement at every boundary.
 */
public final class AutonomousExplorer {

    public interface Callbacks {
        default void onPlan(List<String> plan) {}
        default void onProgress(String message) {}
        default int onToolStart(String toolName, String purpose, Map<String, Object> args, boolean async, boolean readOnly) { return 0; }
        default void onToolSubmitted(int stepNo, String toolName, String remoteTicketId) {}
        default void onToolDone(int stepNo, String toolName, ToolResult result, EvidenceItem evidence) {}
        default void onClarify(String questionId, String missing, String question) {}
        default void onDecision(int turn, ExplorationPlanner.Decision decision) {}
        default void onReview(int turn, String toolName, ResultReviewer.ReviewOutcome outcome) {}
        default void onSqlExecuted(int turn, int stepNo, String toolName, String sql, boolean repaired, ToolResult result, EvidenceItem evidence) {}
        default void onModelChunk(int turn, String chunk) {}
    }

    private final ExplorationPlanner planner;
    private final ControlledSqlExecutor sqlExecutor;
    private final ResultReviewer reviewer;
    private final Map<String, AgentTool> tools;
    private final AuthorizationProvider auth;
    private final Clock clock;

    public AutonomousExplorer(ExplorationPlanner planner,
                              ControlledSqlExecutor sqlExecutor,
                              ResultReviewer reviewer,
                              Map<String, AgentTool> tools,
                              AuthorizationProvider auth,
                              Clock clock) {
        this.planner = Objects.requireNonNull(planner, "planner");
        this.sqlExecutor = sqlExecutor == null ? new ControlledSqlExecutor(null, null, null) : sqlExecutor;
        this.reviewer = reviewer;
        this.tools = tools == null ? Map.of() : Map.copyOf(tools);
        this.auth = auth == null ? AuthorizationProvider.allowAll() : auth;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public ExplorationState advanceOneStep(ExecutionContext execCtx,
                                           ExplorationState state,
                                           List<String> verifiedExperiences,
                                           BudgetLedger budget,
                                           ModelCallContext.ModelCallObserver observer,
                                           Callbacks callbacks) {
        Callbacks cb = callbacks == null ? new Callbacks() {} : callbacks;
        CancellationToken cancel = execCtx.cancellationToken() == null
                ? CancellationToken.none() : execCtx.cancellationToken();
        cancel.throwIfCancelled();

        if (state.isTerminal()) return state;
        if ("QUEUED".equals(state.status)) state.status = "RUNNING";
        if (!"RUNNING".equals(state.status)) return state;

        if (state.turns >= state.maxTurns
                || state.toolExecutions >= state.maxToolExecutions
                || budget.expired() || budget.callsLeft() <= 0 || budget.tokensLeft() <= 0) {
            state.status = state.evidence.isEmpty() ? "FAILED" : "PARTIAL";
            state.stopReason = "BUDGET_EXHAUSTED";
            return state;
        }

        state.turns++;
        cb.onProgress("Turn " + state.turns + ": planning next analytical action");

        List<ToolDefinition> allowedTools = tools.values().stream()
                .map(AgentTool::definition)
                .filter(def -> isAuthorizedForTool(execCtx, def))
                .toList();

        ExplorationPlanner.Decision decision = planner.nextDecision(
                execCtx.runId(), execCtx.domainContext(), state, allowedTools,
                verifiedExperiences, budget, cancel, observer,
                chunk -> cb.onModelChunk(state.turns, chunk)
        );
        if (decision == null) {
            state.status = state.evidence.isEmpty() ? "FAILED" : "PARTIAL";
            state.stopReason = "INVALID_DECISION";
            return state;
        }

        state.lastPlanningModelId = decision.modelId();
        if (decision.hypothesis() != null && !decision.hypothesis().isBlank()) {
            state.currentHypothesis = decision.hypothesis();
        }
        if (!decision.recommendations().isEmpty()) {
            state.recommendations.addAll(decision.recommendations());
        }
        cb.onDecision(state.turns, decision);
        if (!decision.plan().isEmpty()) {
            state.pendingPlan.clear();
            state.pendingPlan.addAll(decision.plan());
            cb.onPlan(List.copyOf(state.pendingPlan));
        }

        switch (decision.action()) {
            case "CLARIFY" -> {
                state.status = "WAITING_USER";
                state.pendingQuestionId = UUID.randomUUID().toString();
                state.clarifyMissing = decision.missing() == null ? "scope" : decision.missing();
                state.clarifyQuestion = decision.question() == null ? "Please clarify the analysis scope." : decision.question();
                state.waitingUserSince = clock.instant();
                state.trace.add("CLARIFY: " + state.clarifyQuestion);
                cb.onClarify(state.pendingQuestionId, state.clarifyMissing, state.clarifyQuestion);
            }
            case "FINISH" -> {
                if (decision.summary() != null) {
                    state.draftSummary = decision.summary();
                }
                state.status = "COMPLETED";
                state.trace.add("FINISH");
            }
            case "CALL_TOOL" -> executeToolDecision(execCtx, state, decision, budget, observer, cb);
            default -> {
                state.status = state.evidence.isEmpty() ? "FAILED" : "PARTIAL";
                state.stopReason = "UNKNOWN_ACTION";
            }
        }
        return state;
    }

    /**
     * Domain-agnostic parallel overlap execution:
     * Executes an independent synchronous read-only tool while an asynchronous tool ticket
     * is durably persisted and executing remotely, without mutating the pending async ticket state.
     */
    public void runAlongsideAsyncTool(ExecutionContext execCtx,
                                      ExplorationState state,
                                      BudgetLedger budget,
                                      ModelCallContext.ModelCallObserver observer,
                                      Callbacks callbacks) {
        if (state.parallelSyncTool == null || state.parallelSyncTool.isBlank()) return;
        String syncToolName = state.parallelSyncTool;
        Map<String, Object> syncArgs = new LinkedHashMap<>(state.parallelSyncArgs);
        String syncPurpose = state.parallelSyncPurpose;
        state.parallelSyncTool = null;
        state.parallelSyncArgs = new LinkedHashMap<>();
        state.parallelSyncPurpose = null;

        CancellationToken cancel = execCtx.cancellationToken() == null
                ? CancellationToken.none() : execCtx.cancellationToken();
        if (cancel.isCancelled() || budget.expired() || budget.callsLeft() <= 0) return;

        AgentTool tool = tools.get(syncToolName);
        if (tool == null || tool.isAsync() || !tool.definition().readOnly()) return;
        if (!isAuthorizedForTool(execCtx, tool.definition())) return;

        Callbacks cb = callbacks == null ? new Callbacks() {} : callbacks;
        cb.onProgress("Running synchronous tool '" + syncToolName + "' alongside in-flight async tool '" + state.pendingAsyncTool + "'");

        String savedAsyncTool = state.pendingAsyncTool;
        String savedAsyncTicket = state.pendingAsyncTicketId;
        int savedAsyncStep = state.pendingAsyncStepNo;
        String savedAsyncPurpose = state.pendingAsyncPurpose;
        String savedAsyncSql = state.pendingAsyncSql;
        String savedStatus = state.status;

        try {
            runSingleTool(execCtx, state, tool, syncPurpose == null ? "parallel_sync" : syncPurpose, syncArgs, budget, observer, cb);
        } catch (CancellationToken.CancelledException cancelled) {
            // Propagate global cancellation so the runtime can register durable remote cancel tickets
            state.pendingAsyncTool = savedAsyncTool;
            state.pendingAsyncTicketId = savedAsyncTicket;
            state.pendingAsyncStepNo = savedAsyncStep;
            state.pendingAsyncPurpose = savedAsyncPurpose;
            state.pendingAsyncSql = savedAsyncSql;
            state.status = savedStatus;
            throw cancelled;
        } catch (RuntimeException syncFailure) {
            // Isolate synchronous tool failure so the in-flight async ticket is never lost or clobbered
            state.dataGaps.add("Parallel synchronous tool '" + syncToolName + "' failed: " + syncFailure.getMessage());
            state.trace.add("PARALLEL_SYNC_FAILED: " + syncToolName + " -> " + syncFailure.getMessage());
        } finally {
            // Preserve async wait state unconditionally
            state.pendingAsyncTool = savedAsyncTool;
            state.pendingAsyncTicketId = savedAsyncTicket;
            state.pendingAsyncStepNo = savedAsyncStep;
            state.pendingAsyncPurpose = savedAsyncPurpose;
            state.pendingAsyncSql = savedAsyncSql;
            state.status = savedStatus;
        }
    }

    public ToolResult pollPendingAsyncTool(ExecutionContext execCtx,
                                           ExplorationState state,
                                           Callbacks callbacks) {
        if (state.pendingAsyncTool == null || state.pendingAsyncTicketId == null) {
            return ToolResult.failed("NO_PENDING_ASYNC_TOOL", "No pending async tool ticket");
        }
        AgentTool tool = tools.get(state.pendingAsyncTool);
        if (tool == null || !isAuthorizedForTool(execCtx, tool.definition())) {
            state.status = "FAILED";
            state.stopReason = "UNAUTHORIZED_ASYNC_POLL";
            return ToolResult.failed("UNAUTHORIZED", "Tool access revoked during async poll");
        }
        Callbacks cb = callbacks == null ? new Callbacks() {} : callbacks;
        ToolResult pollResult = tool.poll(execCtx, state.pendingAsyncTicketId);
        if (pollResult.status() == ToolResult.Status.PENDING) {
            return pollResult;
        }
        EvidenceItem evidence = null;
        if (pollResult.status() == ToolResult.Status.READY || pollResult.status() == ToolResult.Status.EMPTY) {
            evidence = new EvidenceItem(
                    state.nextEvidenceId(),
                    state.pendingAsyncTool,
                    pollResult.title() != null ? pollResult.title() : state.pendingAsyncPurpose,
                    pollResult.data(),
                    clock.instant(),
                    false, null, null,
                    tool.definition().requiredPermissions(),
                    Map.of("domainId", execCtx.domainId())
            );
            state.addEvidence(evidence, protectedColumns(execCtx.domainContext()));
        }
        cb.onToolDone(state.pendingAsyncStepNo, state.pendingAsyncTool, pollResult, evidence);
        state.pendingAsyncTool = null;
        state.pendingAsyncTicketId = null;
        state.pendingAsyncStepNo = 0;
        state.pendingAsyncPurpose = null;
        state.pendingAsyncSql = null;
        state.status = "RUNNING";
        return pollResult;
    }

    public StructuredReport buildReport(String runId, ExplorationState state) {
        return StructuredReportBuilder.build(
                runId,
                state.domainId,
                state.originalQuestion,
                state.status,
                state.stopReason,
                state.draftSummary,
                state.evidence,
                state.assumptions,
                state.dataGaps,
                state.recommendations
        );
    }

    private void executeToolDecision(ExecutionContext execCtx,
                                     ExplorationState state,
                                     ExplorationPlanner.Decision decision,
                                     BudgetLedger budget,
                                     ModelCallContext.ModelCallObserver observer,
                                     Callbacks cb) {
        String toolName = decision.toolName();
        AgentTool tool = toolName == null ? null : tools.get(toolName);
        if (tool == null) {
            state.dataGaps.add("Requested unknown tool: " + toolName);
            state.trace.add("UNKNOWN_TOOL: " + toolName);
            return;
        }
        if (!isAuthorizedForTool(execCtx, tool.definition())) {
            state.status = "FAILED";
            state.stopReason = "UNAUTHORIZED_TOOL";
            return;
        }
        if (tool.isAsync() && state.remoteSubmissions >= state.maxRemoteSubmissions) {
            state.dataGaps.add("Remote async submission limit reached (" + state.maxRemoteSubmissions + ")");
            state.status = state.evidence.isEmpty() ? "FAILED" : "PARTIAL";
            state.stopReason = "REMOTE_SUBMISSION_LIMIT";
            return;
        }

        Map<String, Object> effectiveArgs = new LinkedHashMap<>(decision.arguments());
        // Template reuse path: safely bind parameters onto previously verified query template
        if (decision.templateId() != null && state.queryTemplates.containsKey(decision.templateId())) {
            QueryTemplate tpl = state.queryTemplates.get(decision.templateId());
            String boundSql = tpl.bind(toolName, execCtx.tenantId(), execCtx.domainId(), decision.templateParams());
            effectiveArgs.put("sql", boundSql);
            state.trace.add("TEMPLATE_REUSE: " + decision.templateId());
        }

        // Optional independent cross-model review before executing tool/SQL
        if (reviewer != null && decision.modelId() != null && !decision.modelId().isBlank()) {
            ModelCallContext verifyCtx = new ModelCallContext(
                    execCtx.runId(), state.turns, 5, planner.policyVersion(), "reviewer-v1",
                    budget, decision.modelId(), execCtx.cancellationToken(), observer
            );
            String candidateSql = effectiveArgs.get("sql") == null ? null : String.valueOf(effectiveArgs.get("sql"));
            try {
                ResultReviewer.ReviewOutcome review = reviewer.review(
                        execCtx.domainContext(), state.originalQuestion, toolName, candidateSql,
                        decision.purpose(), state.evidence, verifyCtx
                );
                cb.onReview(state.turns, toolName, review);
                if (review.status() == ResultReviewer.ReviewStatus.NEED_CLARIFY) {
                    state.status = "WAITING_USER";
                    state.pendingQuestionId = UUID.randomUUID().toString();
                    state.clarifyMissing = review.clarifyMissing() == null ? "scope" : review.clarifyMissing();
                    state.clarifyQuestion = review.clarifyQuestion() == null
                            ? "Please clarify your question before querying." : review.clarifyQuestion();
                    state.waitingUserSince = clock.instant();
                    cb.onClarify(state.pendingQuestionId, state.clarifyMissing, state.clarifyQuestion);
                    return;
                }
                if (review.status() == ResultReviewer.ReviewStatus.FAIL) {
                    state.trace.add("REVIEW_REJECTED: " + String.join("; ", review.issues()));
                    return;
                }
                state.remainingGoal = review.remainingGoal();
            } catch (IllegalStateException noCandidate) {
                // If no independent secondary model is configured, note assumption and continue
                state.assumptions.add("Independent cross-model review skipped: " + noCandidate.getMessage());
            }
        }

        runSingleTool(execCtx, state, tool, decision.purpose(), effectiveArgs, budget, observer, cb);

        if ("WAITING_TOOL".equals(state.status)
                && decision.parallelSyncTool() != null
                && !decision.parallelSyncTool().isBlank()
                && state.toolExecutions < state.maxToolExecutions) {
            state.parallelSyncTool = decision.parallelSyncTool();
            state.parallelSyncArgs = new LinkedHashMap<>(decision.parallelSyncArgs());
            state.parallelSyncPurpose = "parallel_" + decision.parallelSyncTool();
        }
    }

    private void runSingleTool(ExecutionContext execCtx,
                               ExplorationState state,
                               AgentTool tool,
                               String purpose,
                               Map<String, Object> args,
                               BudgetLedger budget,
                               ModelCallContext.ModelCallObserver observer,
                               Callbacks cb) {
        String toolName = tool.definition().name();
        state.toolExecutions++;
        if (tool.isAsync()) {
            state.remoteSubmissions++;
        }
        int stepNo = cb.onToolStart(toolName, purpose, args, tool.isAsync(), tool.definition().readOnly());

        ToolResult result;
        String executedSql = args.get("sql") == null ? null : String.valueOf(args.get("sql"));
        boolean repairedSql = false;
        if (executedSql != null) {
            ModelCallContext repairCtx = new ModelCallContext(
                    execCtx.runId(), state.turns, 3, planner.policyVersion(), "sql-repair-v1",
                    budget, null, execCtx.cancellationToken(), observer
            );
            ControlledSqlExecutor.SqlExecutionOutcome outcome = sqlExecutor.execute(
                    execCtx, tool, purpose, executedSql, repairCtx);
            result = outcome.toolResult();
            repairedSql = outcome.repaired();
            if (outcome.executedSql() != null && !outcome.executedSql().isBlank()) {
                executedSql = outcome.executedSql();
            }
            if (outcome.repaired()) {
                state.trace.add("SQL_REPAIRED: " + outcome.executedSql());
            }
        } else {
            result = tool.execute(execCtx, new ToolRequest(toolName, purpose, args));
        }

        if (result.status() == ToolResult.Status.PENDING) {
            state.status = "WAITING_TOOL";
            state.pendingAsyncTool = toolName;
            state.pendingAsyncTicketId = result.remoteTicketId();
            state.pendingAsyncStepNo = stepNo;
            state.pendingAsyncPurpose = purpose;
            state.pendingAsyncSql = executedSql;
            cb.onToolSubmitted(stepNo, toolName, result.remoteTicketId());
            return;
        }

        EvidenceItem evidence = null;
        if (result.status() == ToolResult.Status.READY || result.status() == ToolResult.Status.EMPTY) {
            evidence = new EvidenceItem(
                    state.nextEvidenceId(),
                    toolName,
                    result.title() != null ? result.title() : (purpose != null ? purpose : toolName),
                    result.data(),
                    clock.instant(),
                    false, null, null,
                    tool.definition().requiredPermissions(),
                    Map.of("domainId", execCtx.domainId())
            );
            state.addEvidence(evidence, protectedColumns(execCtx.domainContext()));
        } else if (result.status() == ToolResult.Status.FAILED) {
            state.dataGaps.add("Tool '" + toolName + "' failed (" + result.errorCode() + "): " + result.errorMessage());
            state.trace.add("TOOL_FAILED: " + toolName + " -> " + result.errorCode());
        }
        cb.onSqlExecuted(state.turns, stepNo, toolName, executedSql, repairedSql, result, evidence);
        cb.onToolDone(stepNo, toolName, result, evidence);
    }

    public static java.util.Set<String> protectedColumns(DomainContext domainContext) {
        if (domainContext == null) return java.util.Set.of();
        java.util.Set<String> cols = new java.util.HashSet<>();
        for (io.dataanaagent.spi.domain.DatasetDefinition ds : domainContext.datasets()) {
            if (ds.tenantColumn() != null && !ds.tenantColumn().isBlank()) {
                cols.add(ds.tenantColumn());
            }
        }
        return cols;
    }

    private boolean isAuthorizedForTool(ExecutionContext ctx, ToolDefinition def) {
        List<String> perms = def.requiredPermissions().isEmpty()
                ? List.of("tool:" + def.name())
                : def.requiredPermissions();
        for (String perm : perms) {
            if (!auth.isAllowed(ctx.tenantId(), ctx.ownerId(), ctx.domainId(), perm, Map.of("tool", def.name()))) {
                return false;
            }
        }
        return true;
    }
}
