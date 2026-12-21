package io.dataanaagent.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.core.evidence.EvidenceInsights;
import io.dataanaagent.core.evidence.EvidenceItem;
import io.dataanaagent.core.evidence.ResultReviewer;
import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.core.explore.ExplorationPlanner;
import io.dataanaagent.learning.ExperienceStore;
import io.dataanaagent.learning.model.Experience;
import io.dataanaagent.learning.model.ExperienceScope;
import io.dataanaagent.learning.model.ExperienceStatus;
import io.dataanaagent.runtime.coordinator.AgentRuntime;
import io.dataanaagent.spi.domain.DomainContext;
import io.dataanaagent.spi.storage.ModelCallAuditRecord;
import io.dataanaagent.spi.storage.RunRecord;
import io.dataanaagent.spi.storage.RunRepository;
import io.dataanaagent.spi.tool.ToolResult;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Persistent Agent Trace collector & User Feedback / RSI Correction service.
 * Hooks directly into {@link AgentRuntime} to record every execution stage with redaction,
 * timing, SQL, evidence provenance, token/cost telemetry, and plan adjustments.
 */
@Service
class TraceAndFeedbackService implements AgentRuntime.RunTraceHook {

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Clock clock;
    private final RunRepository runRepo;
    private final AgentRuntime runtime;
    private final ExperienceStore experienceStore;
    private final Map<String, AtomicInteger> runSeq = new ConcurrentHashMap<>();
    private final Map<String, ModelCallAuditRecord> latestModelCall = new ConcurrentHashMap<>();

    TraceAndFeedbackService(JdbcTemplate db, ObjectMapper json, Clock clock,
                            RunRepository runRepo, AgentRuntime runtime,
                            ExperienceStore experienceStore) {
        this.db = db;
        this.json = json;
        this.clock = clock;
        this.runRepo = runRepo;
        this.runtime = runtime;
        this.experienceStore = experienceStore;
        this.runtime.setTraceHook(this);
    }

    record TraceOverview(
            String runId,
            String domainId,
            String sessionId,
            String goal,
            String state,
            long totalDurationMs,
            long inputTokens,
            long outputTokens,
            long totalTokens,
            BigDecimal estimatedCostUsd,
            int modelCallCount,
            int toolCallCount,
            int reusedEvidenceCount,
            int nodeCount,
            Instant createdAt
    ) {}

    record TraceNodeView(
            String nodeId,
            String runId,
            int seq,
            String nodeType,
            String title,
            String status,
            long startOffsetMs,
            long durationMs,
            String inputSummary,
            String outputSummary,
            String toolName,
            String toolArgsJson,
            String sqlText,
            String resultSummary,
            String modelAlias,
            String resolvedModel,
            Long inputTokens,
            Long outputTokens,
            BigDecimal estimatedCostUsd,
            List<String> evidenceIds,
            String errorMessage,
            int retryCount,
            String planChangeReason,
            Instant createdAt
    ) {}

    record FeedbackView(
            String feedbackId,
            String runId,
            String domainId,
            String rating,
            String targetConclusion,
            String correctionText,
            String experienceId,
            Instant createdAt
    ) {}

    record FeedbackRequest(String rating, String targetConclusion, String correctionText) {}

    record TraceDetailView(
            TraceOverview overview,
            List<TraceNodeView> nodes,
            List<StructuredReport.EvidenceCard> evidenceCards,
            List<ModelCallAuditRecord> modelCalls,
            List<FeedbackView> feedback
    ) {}

    // ===================== AgentRuntime.RunTraceHook =====================

    @Override
    public void onRunCreated(RunRecord run, Map<String, String> inheritedFilters, int reusedEvidenceCount) {
        String intent = classifyIntentLabel(run.goal());
        String input = "问题: " + redact(run.goal());
        String out = "识别意图=" + intent
                + (inheritedFilters == null || inheritedFilters.isEmpty() ? "" : " | 继承条件=" + inheritedFilters)
                + (reusedEvidenceCount > 0 ? " | 复用证据=" + reusedEvidenceCount + " 条" : "");
        insertNode(run, "INTENT", "意图识别与上下文继承 (" + intent + ")", "OK", 0L, 2L,
                input, out, null, null, null, null, null, null, null, null, null,
                List.of(), null, 0, null);
    }

    @Override
    public void onSemanticRetrieved(RunRecord run, DomainContext domainContext, List<String> experiences, long durationMs) {
        int tables = domainContext == null ? 0 : domainContext.datasets().size();
        int metrics = domainContext == null ? 0 : domainContext.metrics().size();
        int exps = experiences == null ? 0 : experiences.size();
        String input = "数据源=" + run.domainId() + " (" + tables + " 表)";
        StringBuilder out = new StringBuilder("已注入正式业务语义指标 " + metrics + " 项，检索历史经验/用户纠错 " + exps + " 条");
        if (exps > 0) {
            out.append("\n").append(String.join("\n", experiences.stream().limit(3).toList()));
        }
        insertNode(run, "SEMANTIC_RETRIEVE", "检索业务语义层与历史经验", "OK", 3L, Math.max(1L, durationMs),
                input, redact(out.toString()), null, null, null, null, null, null, null, null, null,
                List.of(), null, 0, null);
    }

    @Override
    public void onModelCall(RunRecord run, ModelCallAuditRecord audit) {
        latestModelCall.put(run.runId(), audit);
    }

    @Override
    public void onDecision(RunRecord run, int turn, ExplorationPlanner.Decision decision, long startOffsetMs, long durationMs) {
        ModelCallAuditRecord last = latestModelCall.get(run.runId());
        String type = turn <= 1 ? "PLAN" : "REPLAN";
        String title = turn <= 1
                ? "第 " + turn + " 轮分析规划 (" + decision.action() + ")"
                : "第 " + turn + " 轮动态调整计划 (" + decision.action() + ")";
        StringBuilder out = new StringBuilder("动作=" + decision.action());
        if (decision.purpose() != null) out.append(" | 目标=").append(decision.purpose());
        if (!decision.plan().isEmpty()) out.append(" | 计划=").append(String.join(" -> ", decision.plan()));
        if (decision.hypothesis() != null) out.append(" | 假设=").append(decision.hypothesis());
        if (decision.summary() != null) out.append(" | 摘要=").append(truncate(decision.summary(), 240));

        String changeReason = decision.planChangeReason();
        if (changeReason == null && turn > 1) {
            changeReason = "基于前序查询证据继续下钻或收敛结论";
        }
        insertNode(run, type, title, "OK", startOffsetMs, durationMs,
                "Turn " + turn + " | complexity=" + decision.complexity(),
                redact(out.toString()),
                decision.toolName(),
                decision.arguments().isEmpty() ? null : redact(writeJson(decision.arguments())),
                decision.arguments().get("sql") == null ? null : String.valueOf(decision.arguments().get("sql")),
                null,
                last == null ? null : last.modelAlias(),
                decision.modelId() != null ? decision.modelId() : (last == null ? null : last.resolvedModel()),
                last == null ? null : last.inputTokens(),
                last == null ? null : last.outputTokens(),
                last == null ? null : last.estimatedCostUsd(),
                List.of(), null,
                last != null && last.fallbackReason() != null ? 1 : 0,
                changeReason);
    }

    @Override
    public void onReview(RunRecord run, int turn, String toolName, ResultReviewer.ReviewOutcome outcome, long startOffsetMs, long durationMs) {
        ModelCallAuditRecord last = latestModelCall.get(run.runId());
        String status = outcome.status() == ResultReviewer.ReviewStatus.PASS ? "OK" : "ERROR";
        String out = "复核结论=" + outcome.status().name()
                + (outcome.issues().isEmpty() ? "" : " | 问题=" + String.join("; ", outcome.issues()));
        insertNode(run, "REVIEW", "跨模型独立复核 (" + outcome.status().name() + ")", status,
                startOffsetMs, durationMs,
                "Turn " + turn + " | tool=" + toolName,
                redact(out),
                toolName, null, null, null,
                last == null ? null : last.modelAlias(),
                outcome.reviewerModelId() != null ? outcome.reviewerModelId() : (last == null ? null : last.resolvedModel()),
                last == null ? null : last.inputTokens(),
                last == null ? null : last.outputTokens(),
                last == null ? null : last.estimatedCostUsd(),
                List.of(),
                outcome.issues().isEmpty() ? null : String.join("; ", outcome.issues()),
                0, null);
    }

    @Override
    public void onSqlExecuted(RunRecord run, int turn, int stepNo, String toolName, String sql,
                              boolean repaired, ToolResult result, EvidenceItem evidence,
                              long startOffsetMs, long durationMs) {
        String status = result.status() == ToolResult.Status.FAILED ? "ERROR" : (repaired ? "RETRIED" : "OK");
        String title = "SQL 查询执行 #" + stepNo + (evidence != null ? " [" + evidence.id() + "]" : "");
        String resSummary;
        if (result.status() == ToolResult.Status.FAILED) {
            resSummary = "失败: " + result.errorCode() + " - " + result.errorMessage();
        } else if (result.data() != null) {
            int rc = result.data().rowCount();
            resSummary = "返回 " + rc + " 行，字段=" + result.data().columns()
                    + (result.data().truncated() ? " (已截断)" : "")
                    + (rc > 0 ? " | 样例=" + result.data().rows().subList(0, Math.min(3, rc)) : "");
        } else {
            resSummary = result.status().name();
        }
        List<String> evIds = evidence == null ? List.of() : List.of(evidence.id());
        insertNode(run, "SQL_EXEC", title, status, startOffsetMs, durationMs,
                "Step #" + stepNo + " | tool=" + toolName,
                redact(resSummary),
                toolName,
                sql == null ? null : writeJson(Map.of("sql", sql)),
                sql,
                redact(resSummary),
                null, null, null, null, null,
                evIds,
                result.status() == ToolResult.Status.FAILED ? redact(result.errorMessage()) : null,
                repaired ? 1 : 0,
                repaired ? "SQL 校验/执行失败后触发自动修复重试" : null);

        // If quantitative attribution insights are detected from this evidence, emit an ATTRIBUTION node
        if (evidence != null && evidence.data() != null && !evidence.data().rows().isEmpty()) {
            List<EvidenceInsights.Insight> insights = EvidenceInsights.analyze(List.of(evidence));
            for (EvidenceInsights.Insight ins : insights) {
                if ("ATTRIBUTION".equals(ins.kind())) {
                    insertNode(run, "ATTRIBUTION", "归因贡献度计算 [" + evidence.id() + "]", "OK",
                            startOffsetMs + durationMs, 1L,
                            "证据=" + evidence.id() + " (" + evidence.title() + ")",
                            String.join(" ", ins.statements()),
                            null, null, null, null, null, null, null, null, null,
                            List.of(evidence.id()), null, 0, null);
                }
            }
        }
    }

    @Override
    public void onClarify(RunRecord run, String questionId, String missing, String question, long startOffsetMs) {
        insertNode(run, "CLARIFY", "向用户发起澄清确认", "OK", startOffsetMs, 1L,
                "缺失信息=" + missing, redact(question), null, null, null, null,
                null, null, null, null, null, List.of(), null, 0, null);
    }

    @Override
    public void onRunFinished(RunRecord run, StructuredReport report, long totalDurationMs) {
        int evCount = report == null || report.evidenceCards() == null ? 0 : report.evidenceCards().size();
        int concCount = report == null || report.conclusions() == null ? 0 : report.conclusions().size();
        List<String> evIds = report == null || report.sources() == null ? List.of()
                : report.sources().stream().map(StructuredReport.SourceRef::evidenceId).toList();
        String status = report != null && "COMPLETED".equals(report.status()) ? "OK" : "ERROR";
        String out = report == null ? "Run ended"
                : "状态=" + report.status() + " | 结论数=" + concCount + " | 证据数=" + evCount
                + " | 摘要=" + truncate(report.executiveSummary(), 260);
        // Emit an ATTRIBUTION node summarizing multi-evidence synthesis when conclusions exist and no per-SQL ATTRIBUTION was emitted yet
        if (report != null && report.conclusions() != null && !report.conclusions().isEmpty()
                && evCount > 0) {
            Integer existingAttr = db.queryForObject(
                    "SELECT COUNT(*) FROM agent_trace_node WHERE run_id = ? AND node_type = 'ATTRIBUTION'",
                    Integer.class, run.runId());
            if (existingAttr == null || existingAttr == 0) {
                String synthesis = report.conclusions().stream()
                        .map(StructuredReport.Conclusion::statement)
                        .limit(3)
                        .reduce((a, b) -> a + "；" + b).orElse(report.executiveSummary());
                insertNode(run, "ATTRIBUTION", "多证据归因与洞察综合", "OK",
                        Math.max(0L, totalDurationMs - 4L), 2L,
                        "综合 " + evCount + " 项 SQL 证据与业务语义进行归因计算",
                        redact(truncate(synthesis, 400)),
                        null, null, null, null, null, null, null, null, null,
                        evIds, null, 0, null);
            }
        }
        insertNode(run, "REPORT", "生成证据溯源分析报告", status, Math.max(0L, totalDurationMs - 2L), 2L,
                "汇总 " + evCount + " 项证据并生成结构化报告", redact(out),
                null, null, null, null, null, null, null, null, null,
                evIds,
                report != null && !"COMPLETED".equals(report.status()) ? report.stopReason() : null,
                0, null);
        runSeq.remove(run.runId());
        latestModelCall.remove(run.runId());
    }

    @Override
    public void onError(RunRecord run, String stage, String errorMessage, long startOffsetMs) {
        insertNode(run, "ERROR", "执行异常 (" + stage + ")", "ERROR", startOffsetMs, 1L,
                "阶段=" + stage, redact(errorMessage), null, null, null, null,
                null, null, null, null, null, List.of(), redact(errorMessage), 0, null);
    }

    // ===================== Query & Rerun APIs =====================

    List<TraceOverview> listTraces(AgentSettings.Account account, int limit) {
        int capped = Math.max(1, Math.min(100, limit));
        return db.query("""
                SELECT run_id, domain_id, session_id, goal, state, state_json, created_at, updated_at
                FROM agent_run
                WHERE tenant_id = ? AND owner_id = ?
                ORDER BY created_at DESC, run_id DESC
                LIMIT ?
                """, (rs, i) -> buildOverviewFromRow(rs), account.tenant(), account.name(), capped);
    }

    TraceDetailView getTraceDetail(AgentSettings.Account account, String runId) {
        RunRecord run = runRepo.findRun(runId)
                .filter(r -> account.tenant().equals(r.tenantId()) && account.name().equals(r.ownerId()))
                .orElseThrow(() -> new NoSuchElementException("Trace run not found: " + runId));

        List<TraceNodeView> nodes = db.query("""
                SELECT node_id, run_id, seq, node_type, title, status, start_offset_ms, duration_ms,
                       input_summary, output_summary, tool_name, tool_args_json, sql_text, result_summary,
                       model_alias, resolved_model, input_tokens, output_tokens, estimated_cost_usd,
                       evidence_ids_json, error_message, retry_count, plan_change_reason, created_at
                FROM agent_trace_node
                WHERE run_id = ? AND tenant_id = ? AND owner_id = ?
                ORDER BY seq ASC
                """, (rs, i) -> mapNode(rs), runId, account.tenant(), account.name());

        List<ModelCallAuditRecord> calls = runRepo.listModelCalls(runId);
        StructuredReport report = runtime.extractReport(run);
        List<StructuredReport.EvidenceCard> cards = report == null || report.evidenceCards() == null
                ? List.of() : report.evidenceCards();
        List<FeedbackView> feedback = listFeedbackForRun(account, runId);

        TraceOverview overview = computeOverview(run, calls, nodes.size());
        return new TraceDetailView(overview, nodes, cards, calls, feedback);
    }

    RunRecord rerun(AgentSettings.Account account, String runId) {
        RunRecord orig = runRepo.findRun(runId)
                .filter(r -> account.tenant().equals(r.tenantId()) && account.name().equals(r.ownerId()))
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
        return runtime.createRun(new AgentRuntime.CreateRunRequest(
                account.tenant(), account.name(), orig.sessionId(), orig.domainId(),
                orig.goal(), orig.mode(), "rerun_" + UUID.randomUUID().toString().replace("-", ""),
                null, Map.of(), false
        ));
    }

    // ===================== Feedback & RSI Correction =====================

    FeedbackView submitFeedback(AgentSettings.Account account, String runId, FeedbackRequest req) {
        if (req == null || req.correctionText() == null || req.correctionText().isBlank()) {
            throw new IllegalArgumentException("反馈或纠错内容不能为空");
        }
        RunRecord run = runRepo.findRun(runId)
                .filter(r -> account.tenant().equals(r.tenantId()) && account.name().equals(r.ownerId()))
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));

        String rating = req.rating() == null ? "CORRECTION" : req.rating().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("POSITIVE", "NEGATIVE", "CORRECTION").contains(rating)) {
            throw new IllegalArgumentException("不支持的反馈类型: " + rating);
        }

        Instant now = clock.instant();
        String feedbackId = "fb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String experienceId = null;

        // Persist user correction / negative feedback directly into RSI ExperienceStore as ACTIVE user-verified lesson
        if ("CORRECTION".equals(rating) || "NEGATIVE".equals(rating)) {
            experienceId = "exp_fb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            String title = (req.targetConclusion() == null || req.targetConclusion().isBlank())
                    ? "用户纠错规则 (" + run.domainId() + ")"
                    : "用户纠错: " + truncate(req.targetConclusion().trim(), 64);
            String content = req.correctionText().trim();
            Experience exp = new Experience(
                    experienceId,
                    ExperienceScope.USER,
                    ExperienceStatus.CANDIDATE,
                    account.tenant(),
                    run.domainId(),
                    run.domainId(),
                    account.name(),
                    title,
                    content,
                    List.of("user_feedback", rating.toLowerCase(Locale.ROOT)),
                    1,
                    0.95,
                    runId,
                    now,
                    now.plus(Duration.ofDays(90))
            );
            experienceStore.save(exp);
            experienceStore.transitionStatus(experienceId, ExperienceStatus.VERIFIED);
            experienceStore.transitionStatus(experienceId, ExperienceStatus.ACTIVE);
        }

        db.update("""
                INSERT INTO agent_feedback (
                    feedback_id, run_id, tenant_id, owner_id, domain_id, rating,
                    target_conclusion, correction_text, experience_id, created_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?)
                """,
                feedbackId, runId, account.tenant(), account.name(), run.domainId(), rating,
                req.targetConclusion() == null ? "" : truncate(req.targetConclusion().trim(), 500),
                req.correctionText().trim(), experienceId, Timestamp.from(now));

        return new FeedbackView(feedbackId, runId, run.domainId(), rating,
                req.targetConclusion() == null ? "" : req.targetConclusion().trim(),
                req.correctionText().trim(), experienceId, now);
    }

    List<FeedbackView> listFeedbackForRun(AgentSettings.Account account, String runId) {
        return db.query("""
                SELECT feedback_id, run_id, domain_id, rating, target_conclusion,
                       correction_text, experience_id, created_at
                FROM agent_feedback
                WHERE run_id = ? AND tenant_id = ? AND owner_id = ?
                ORDER BY created_at DESC
                """, (rs, i) -> mapFeedback(rs), runId, account.tenant(), account.name());
    }

    List<FeedbackView> listAllFeedback(AgentSettings.Account account) {
        return db.query("""
                SELECT feedback_id, run_id, domain_id, rating, target_conclusion,
                       correction_text, experience_id, created_at
                FROM agent_feedback
                WHERE tenant_id = ? AND owner_id = ?
                ORDER BY created_at DESC LIMIT 100
                """, (rs, i) -> mapFeedback(rs), account.tenant(), account.name());
    }

    // ===================== Helpers =====================

    private void insertNode(RunRecord run, String nodeType, String title, String status,
                            long startOffsetMs, long durationMs, String inputSummary, String outputSummary,
                            String toolName, String toolArgsJson, String sqlText, String resultSummary,
                            String modelAlias, String resolvedModel, Long inputTokens, Long outputTokens,
                            BigDecimal costUsd, List<String> evidenceIds, String errorMessage,
                            int retryCount, String planChangeReason) {
        int seq = runSeq.computeIfAbsent(run.runId(), k -> {
            Integer max = db.queryForObject("SELECT COALESCE(MAX(seq), 0) FROM agent_trace_node WHERE run_id = ?",
                    Integer.class, run.runId());
            return new AtomicInteger(max == null ? 0 : max);
        }).incrementAndGet();

        String nodeId = "tn_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        db.update("""
                INSERT INTO agent_trace_node (
                    node_id, run_id, tenant_id, owner_id, seq, node_type, title, status,
                    start_offset_ms, duration_ms, input_summary, output_summary, tool_name,
                    tool_args_json, sql_text, result_summary, model_alias, resolved_model,
                    input_tokens, output_tokens, estimated_cost_usd, evidence_ids_json,
                    error_message, retry_count, plan_change_reason, created_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                nodeId, run.runId(), run.tenantId(), run.ownerId(), seq, nodeType, truncate(title, 250), status,
                Math.max(0L, startOffsetMs), Math.max(0L, durationMs),
                inputSummary, outputSummary, toolName, toolArgsJson, sqlText, resultSummary,
                modelAlias, resolvedModel, inputTokens, outputTokens, costUsd,
                writeJson(evidenceIds == null ? List.of() : evidenceIds),
                truncate(errorMessage, 1000), retryCount, truncate(planChangeReason, 500),
                Timestamp.from(clock.instant()));
    }

    private TraceOverview buildOverviewFromRow(ResultSet rs) throws SQLException {
        String runId = rs.getString(1);
        String domainId = rs.getString(2);
        String sessionId = rs.getString(3);
        String goal = rs.getString(4);
        String state = rs.getString(5);
        String stateJson = rs.getString(6);
        Instant created = rs.getTimestamp(7).toInstant();
        Instant updated = rs.getTimestamp(8).toInstant();
        long duration = Math.max(1L, Duration.between(created, updated).toMillis());
        List<ModelCallAuditRecord> calls = runRepo.listModelCalls(runId);
        int toolCalls = runRepo.listSteps(runId).size();
        Integer nodeCount = db.queryForObject("SELECT COUNT(*) FROM agent_trace_node WHERE run_id = ?", Integer.class, runId);
        return aggregateOverview(runId, domainId, sessionId, goal, state, stateJson, duration, calls, toolCalls,
                nodeCount == null ? 0 : nodeCount, created);
    }

    private TraceOverview computeOverview(RunRecord run, List<ModelCallAuditRecord> calls, int nodeCount) {
        long duration = (run.createdAt() != null && run.updatedAt() != null)
                ? Math.max(1L, Duration.between(run.createdAt(), run.updatedAt()).toMillis()) : 1L;
        int toolCalls = runRepo.listSteps(run.runId()).size();
        return aggregateOverview(run.runId(), run.domainId(), run.sessionId(), run.goal(),
                run.state().name(), run.stateJson(), duration, calls, toolCalls, nodeCount, run.createdAt());
    }

    private TraceOverview aggregateOverview(String runId, String domainId, String sessionId, String goal,
                                            String state, String stateJson, long durationMs,
                                            List<ModelCallAuditRecord> calls, int toolCalls,
                                            int nodeCount, Instant createdAt) {
        long inTok = 0L, outTok = 0L;
        BigDecimal cost = BigDecimal.ZERO;
        for (ModelCallAuditRecord c : calls) {
            if (c.inputTokens() != null) inTok += c.inputTokens();
            if (c.outputTokens() != null) outTok += c.outputTokens();
            if (c.estimatedCostUsd() != null) cost = cost.add(c.estimatedCostUsd());
        }
        int reused = countReusedEvidence(stateJson);
        return new TraceOverview(runId, domainId, sessionId, goal, state, durationMs,
                inTok, outTok, inTok + outTok, cost, calls.size(), toolCalls, reused, nodeCount, createdAt);
    }

    private int countReusedEvidence(String stateJson) {
        if (stateJson == null || stateJson.isBlank()) return 0;
        try {
            var root = json.readTree(stateJson);
            int count = 0;
            if (root.path("evidence").isArray()) {
                for (var n : root.path("evidence")) {
                    if (n.path("reused").asBoolean(false)) count++;
                }
            }
            return count;
        } catch (Exception ex) {
            return 0;
        }
    }

    private TraceNodeView mapNode(ResultSet rs) throws SQLException {
        return new TraceNodeView(
                rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getLong(7), rs.getLong(8), rs.getString(9), rs.getString(10),
                rs.getString(11), rs.getString(12), rs.getString(13), rs.getString(14),
                rs.getString(15), rs.getString(16),
                rs.getObject(17) == null ? null : rs.getLong(17),
                rs.getObject(18) == null ? null : rs.getLong(18),
                rs.getBigDecimal(19),
                readStringList(rs.getString(20)),
                rs.getString(21), rs.getInt(22), rs.getString(23),
                rs.getTimestamp(24).toInstant()
        );
    }

    private static FeedbackView mapFeedback(ResultSet rs) throws SQLException {
        return new FeedbackView(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7),
                rs.getTimestamp(8).toInstant()
        );
    }

    private static String classifyIntentLabel(String goal) {
        if (goal == null) return "指标查询";
        String l = goal.toLowerCase(Locale.ROOT);
        if (l.contains("为什么") || l.contains("原因") || l.contains("归因") || l.contains("下降") || l.contains("why"))
            return "异常归因分析";
        if (l.contains("趋势") || l.contains("走势") || l.contains("每天") || l.contains("trend"))
            return "时间趋势分析";
        if (l.contains("对比") || l.contains("比较") || l.contains("vs") || l.contains("compare"))
            return "维度对比分析";
        return "指标查询与下钻";
    }

    private List<String> readStringList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try { return json.readValue(raw, new TypeReference<List<String>>() {}); }
        catch (Exception ex) { return List.of(); }
    }

    private String writeJson(Object obj) {
        try { return json.writeValueAsString(obj); }
        catch (Exception ex) { return "[]"; }
    }

    private static String redact(String s) {
        return SecretCipher.redactText(s);
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
