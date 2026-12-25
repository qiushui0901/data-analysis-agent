package io.dataanaagent.app;

import io.dataanaagent.spi.tool.AgentTool;
import io.dataanaagent.spi.tool.ToolDefinition;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 统一工具注册中心（v0.7）：
 * - 统一管理 builtin / skill / mcp 三类工具元数据（参数 Schema、风险等级 L0–L4、权限要求、超时、启停状态）；
 * - 执行服务端工具权限、启停状态、风险等级与参数契约校验；
 * - 持久化记录工具调用审计日志（按租户与所有者隔离）。
 */
@Service
class ToolRegistryService {

    enum SourceType { BUILTIN, SKILL, MCP }

    enum RiskLevel {
        L0(0, "无副作用本地操作"),
        L1(1, "只读记忆/知识/文本草稿"),
        L2(2, "受控只读数据查询或只读外部调用"),
        L3(3, "外部写入或状态变更（默认拒绝）"),
        L4(4, "高危不可逆操作（系统禁止）");

        final int level;
        final String label;

        RiskLevel(int level, String label) {
            this.level = level;
            this.label = label;
        }

        boolean exceeds(RiskLevel maxAllowed) {
            return this.level > maxAllowed.level;
        }
    }

    record ToolMetadata(
            String toolId,
            String displayName,
            String description,
            Map<String, Object> parameterSchema,
            SourceType sourceType,
            String sourceRef,
            RiskLevel riskLevel,
            List<String> requiredPermissions,
            int timeoutMs,
            boolean readOnly,
            boolean enabled,
            boolean toggleable,
            AssistantPlan.Tool assistantTool
    ) {}

    record ToolAuditEntry(
            String auditId,
            String turnId,
            String toolId,
            String sourceType,
            String riskLevel,
            String outcome,
            long latencyMs,
            String detail,
            Instant createdAt
    ) {}

    record ValidationResult(
            boolean valid,
            String errorCode,
            String message,
            ToolMetadata tool
    ) {
        static ValidationResult ok(ToolMetadata tool) {
            return new ValidationResult(true, null, "校验通过", tool);
        }
        static ValidationResult fail(String code, String msg, ToolMetadata tool) {
            return new ValidationResult(false, code, msg, tool);
        }
    }

    private static final Set<String> NON_TOGGLEABLE_SAFETY_TOOLS = Set.of(
            "builtin.status", "builtin.clarify", "builtin.deny"
    );

    private final JdbcTemplate db;
    private final RuntimeConfig.Catalog catalog;
    private final Clock clock;
    private final Map<String, ToolMetadata> builtinCatalog;

    ToolRegistryService(JdbcTemplate db, RuntimeConfig.Catalog catalog, Clock clock) {
        this.db = db;
        this.catalog = catalog;
        this.clock = clock;
        this.builtinCatalog = buildBuiltinCatalog(catalog);
    }

    static String builtinToolId(AssistantPlan.Tool tool) {
        return "builtin." + tool.name().toLowerCase(Locale.ROOT);
    }

    private static Map<String, ToolMetadata> buildBuiltinCatalog(RuntimeConfig.Catalog catalog) {
        Map<String, ToolMetadata> map = new LinkedHashMap<>();
        registerBuiltin(map, AssistantPlan.Tool.REPLY, "通用问答与草稿",
                "基于上下文直接回答概念问题或起草公告、文案与汇总文本",
                schemaObj(Map.of("goal", Map.of("type", "string", "description", "用户问题或写作指令")), List.of("goal")),
                RiskLevel.L1, 30_000, true);
        registerBuiltin(map, AssistantPlan.Tool.PROPOSAL, "活动方案起草",
                "结合业务背景或已核验数据起草结构化活动策划方案",
                schemaObj(Map.of("goal", Map.of("type", "string", "description", "方案目标")), List.of("goal")),
                RiskLevel.L1, 30_000, true);
        registerBuiltin(map, AssistantPlan.Tool.STATUS, "执行状态与能力自检",
                "本地读取上一轮执行状态、错误原因或当前账号可用能力，不调用大模型",
                schemaObj(Map.of(), List.of()),
                RiskLevel.L0, 2_000, true);
        registerBuiltin(map, AssistantPlan.Tool.MEMORY, "历史结论引用",
                "读取同会话历史轮次的结论与证据引用，不触发重复查库",
                schemaObj(Map.of("referenceTurnId", Map.of("type", "string", "description", "引用轮次 ID，可选")), List.of()),
                RiskLevel.L1, 3_000, true);
        registerBuiltin(map, AssistantPlan.Tool.EDIT, "结果复用与图表复算",
                "基于已有完整证据卡进行本地筛选、占比复算与图表类型切换",
                schemaObj(Map.of("instruction", Map.of("type", "string", "description", "筛选/占比/换图指令")), List.of("instruction")),
                RiskLevel.L1, 5_000, true);
        registerBuiltin(map, AssistantPlan.Tool.MATH, "精确算式计算",
                "本地 BigDecimal 精确四则运算，不依赖模型心算",
                schemaObj(Map.of("expression", Map.of("type", "string", "description", "数学算式")), List.of("expression")),
                RiskLevel.L0, 2_000, true);
        registerBuiltin(map, AssistantPlan.Tool.KNOWLEDGE, "项目知识检索",
                "从已注册的项目知识源检索业务口径、指标定义与规则文档",
                schemaObj(Map.of("query", Map.of("type", "string", "description", "知识查询词")), List.of("query")),
                RiskLevel.L1, 5_000, true);
        registerBuiltin(map, AssistantPlan.Tool.ANALYSIS, "受控只读数据分析",
                "委派自主分析引擎对已授权数据源执行只读 SQL 探索、聚合与复核",
                schemaObj(Map.of(
                        "domainId", Map.of("type", "string", "description", "数据源 ID"),
                        "goal", Map.of("type", "string", "description", "分析目标")
                ), List.of("domainId", "goal")),
                RiskLevel.L2, 120_000, true);
        registerBuiltin(map, AssistantPlan.Tool.CLARIFY, "条件澄清追问",
                "当缺少数据源、指标口径或时间范围时向用户追问，禁止擅自假设",
                schemaObj(Map.of("question", Map.of("type", "string", "description", "澄清问题")), List.of()),
                RiskLevel.L0, 2_000, true);
        registerBuiltin(map, AssistantPlan.Tool.DENY, "高风险操作拦截",
                "拦截删除、写入、转账、群发、改权等高风险操作请求",
                schemaObj(Map.of("reason", Map.of("type", "string", "description", "拦截原因")), List.of()),
                RiskLevel.L0, 2_000, true);

        // v0.8 企业知识与文件工具（统一注册与审计）
        map.put("builtin.kb.search", new ToolMetadata(
                "builtin.kb.search", "企业知识库混合检索",
                "按租户与作用域执行 BM25 与向量混合检索，返回文档版本、章节与原文引用片段",
                schemaObj(Map.of("query", Map.of("type", "string", "description", "检索词")), List.of("query")),
                SourceType.BUILTIN, "knowledge", RiskLevel.L1,
                List.of("assistant:KNOWLEDGE"), 5_000, true, true, true, AssistantPlan.Tool.KNOWLEDGE));
        map.put("builtin.file.read", new ToolMetadata(
                "builtin.file.read", "文件解析与表格预览",
                "读取已上传的文档或 CSV/Excel 表格，提取结构化 Schema、统计摘要与文本分块",
                schemaObj(Map.of("fileId", Map.of("type", "string", "description", "文件 ID")), List.of("fileId")),
                SourceType.BUILTIN, "files", RiskLevel.L1,
                List.of("assistant:KNOWLEDGE"), 10_000, true, true, true, AssistantPlan.Tool.KNOWLEDGE));
        map.put("builtin.file.export", new ToolMetadata(
                "builtin.file.export", "成果文件生成导出",
                "将分析报告或表格结果导出为 Markdown、CSV 或标准 Excel (.xlsx) 并归档到文件中心",
                schemaObj(Map.of("runId", Map.of("type", "string"), "format", Map.of("type", "string")), List.of("runId", "format")),
                SourceType.BUILTIN, "files", RiskLevel.L1,
                List.of("assistant:REPLY"), 10_000, true, true, true, AssistantPlan.Tool.REPLY));

        if (catalog != null && catalog.tools() != null) {
            for (AgentTool agentTool : catalog.tools().values()) {
                ToolDefinition def = agentTool.definition();
                String id = "builtin." + def.name();
                map.put(id, new ToolMetadata(
                        id,
                        "只读 SQL 执行器 (" + def.name() + ")",
                        def.description(),
                        def.inputSchema(),
                        SourceType.BUILTIN,
                        "runtime",
                        def.readOnly() ? RiskLevel.L2 : RiskLevel.L3,
                        def.requiredPermissions(),
                        30_000,
                        def.readOnly(),
                        true,
                        false,
                        AssistantPlan.Tool.ANALYSIS
                ));
            }
        }
        return Collections.unmodifiableMap(map);
    }

    private static void registerBuiltin(Map<String, ToolMetadata> map, AssistantPlan.Tool tool,
                                        String displayName, String desc, Map<String, Object> schema,
                                        RiskLevel risk, int timeoutMs, boolean readOnly) {
        String id = builtinToolId(tool);
        boolean toggleable = !NON_TOGGLEABLE_SAFETY_TOOLS.contains(id);
        map.put(id, new ToolMetadata(
                id, displayName, desc, schema, SourceType.BUILTIN, "core",
                risk, List.of("assistant:" + tool.name()), timeoutMs, readOnly, true, toggleable, tool
        ));
    }

    private static Map<String, Object> schemaObj(Map<String, Object> props, List<String> required) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "object");
        m.put("properties", props);
        m.put("required", required);
        return Collections.unmodifiableMap(m);
    }

    Map<String, Boolean> loadStateOverrides(AgentSettings.Account account) {
        Map<String, Boolean> overrides = new HashMap<>();
        db.query("SELECT tool_id, enabled FROM agent_tool_state WHERE tenant_id = ? AND owner_id = ?",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> overrides.put(rs.getString(1), rs.getBoolean(2)),
                account.tenant(), account.name());
        return overrides;
    }

    List<ToolMetadata> listBuiltinTools(AgentSettings.Account account) {
        Map<String, Boolean> overrides = loadStateOverrides(account);
        List<ToolMetadata> list = new ArrayList<>();
        for (ToolMetadata base : builtinCatalog.values()) {
            boolean accountPermitted = base.assistantTool() == null || account.allowed(base.assistantTool());
            boolean enabled = accountPermitted && (!base.toggleable() || overrides.getOrDefault(base.toolId(), base.enabled()));
            list.add(withEnabled(base, enabled));
        }
        return list;
    }

    List<ToolMetadata> listAllTools(AgentSettings.Account account,
                                    List<ToolMetadata> skillTools,
                                    List<ToolMetadata> mcpTools) {
        Map<String, Boolean> overrides = loadStateOverrides(account);
        List<ToolMetadata> result = new ArrayList<>(listBuiltinTools(account));
        if (skillTools != null) {
            for (ToolMetadata t : skillTools) {
                boolean enabled = t.enabled() && overrides.getOrDefault(t.toolId(), true);
                result.add(withEnabled(t, enabled));
            }
        }
        if (mcpTools != null) {
            for (ToolMetadata t : mcpTools) {
                boolean enabled = t.enabled() && t.readOnly() && overrides.getOrDefault(t.toolId(), true);
                result.add(withEnabled(t, enabled));
            }
        }
        return result;
    }

    boolean isAssistantToolEnabled(AgentSettings.Account account, AssistantPlan.Tool tool) {
        if (!account.allowed(tool)) return false;
        String id = builtinToolId(tool);
        if (NON_TOGGLEABLE_SAFETY_TOOLS.contains(id)) return true;
        List<Boolean> rows = db.query(
                "SELECT enabled FROM agent_tool_state WHERE tenant_id = ? AND owner_id = ? AND tool_id = ?",
                (rs, i) -> rs.getBoolean(1), account.tenant(), account.name(), id);
        return rows.isEmpty() || Boolean.TRUE.equals(rows.get(0));
    }

    ToolMetadata toggleTool(AgentSettings.Account account, String toolId, boolean enabled,
                            List<ToolMetadata> extraTools) {
        ToolMetadata target = findTool(account, toolId, extraTools)
                .orElseThrow(() -> new NoSuchElementException("未找到工具：" + toolId));
        if (!target.toggleable()) {
            throw new IllegalArgumentException("安全核心工具不允许停用：" + toolId);
        }
        if (!target.readOnly() && enabled) {
            throw new IllegalArgumentException("非只读高风险工具禁止直接启用：" + toolId);
        }
        if (target.assistantTool() != null && !account.allowed(target.assistantTool())) {
            throw new SecurityException("当前账号无权操作该工具：" + toolId);
        }
        db.update("""
                MERGE INTO agent_tool_state (tenant_id, owner_id, tool_id, enabled, updated_at)
                KEY (tenant_id, owner_id, tool_id) VALUES (?, ?, ?, ?, ?)
                """, account.tenant(), account.name(), toolId, enabled, Timestamp.from(clock.instant()));
        return withEnabled(target, enabled);
    }

    Optional<ToolMetadata> findTool(AgentSettings.Account account, String toolId, List<ToolMetadata> extraTools) {
        if (toolId == null || toolId.isBlank()) return Optional.empty();
        List<ToolMetadata> all = new ArrayList<>(listBuiltinTools(account));
        if (extraTools != null) all.addAll(extraTools);
        return all.stream().filter(t -> t.toolId().equals(toolId)).findFirst();
    }

    ValidationResult validateInvocation(AgentSettings.Account account,
                                        String toolId,
                                        Map<String, Object> arguments,
                                        RiskLevel maxAllowedRisk,
                                        List<ToolMetadata> extraTools) {
        RiskLevel ceiling = maxAllowedRisk == null ? RiskLevel.L2 : maxAllowedRisk;
        Optional<ToolMetadata> opt = findTool(account, toolId, extraTools);
        if (opt.isEmpty()) {
            return ValidationResult.fail("TOOL_NOT_FOUND", "工具未在统一注册中心注册：" + toolId, null);
        }
        ToolMetadata meta = opt.get();
        if (!meta.readOnly() || meta.riskLevel().exceeds(ceiling)) {
            return ValidationResult.fail("TOOL_RISK_DENIED",
                    "工具风险等级 " + meta.riskLevel() + " 超过允许上限 " + ceiling + "，已拒绝调用", meta);
        }
        if (meta.assistantTool() != null && !account.allowed(meta.assistantTool())) {
            return ValidationResult.fail("TOOL_PERMISSION_DENIED", "当前账号缺少工具执行权限：" + toolId, meta);
        }
        Map<String, Boolean> overrides = loadStateOverrides(account);
        boolean effectiveEnabled = meta.enabled() && (!meta.toggleable() || overrides.getOrDefault(meta.toolId(), true));
        if (!effectiveEnabled) {
            return ValidationResult.fail("TOOL_DISABLED", "工具当前处于停用状态：" + toolId, meta);
        }
        // 校验必填参数契约
        Object reqObj = meta.parameterSchema().get("required");
        if (reqObj instanceof List<?> reqList) {
            Map<String, Object> args = arguments == null ? Map.of() : arguments;
            for (Object field : reqList) {
                String key = String.valueOf(field);
                Object val = args.get(key);
                if (val == null || String.valueOf(val).isBlank()) {
                    return ValidationResult.fail("TOOL_INVALID_ARGS", "缺少必填参数：" + key, meta);
                }
            }
        }
        return ValidationResult.ok(withEnabled(meta, effectiveEnabled));
    }

    void recordAudit(AgentSettings.Account account, String turnId, String toolId,
                     SourceType sourceType, RiskLevel riskLevel, String outcome,
                     long latencyMs, String detail) {
        String id = "aud_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String safeDetail = detail == null ? "" : SecretCipher.redactText(detail);
        if (safeDetail.length() > 950) safeDetail = safeDetail.substring(0, 950);
        db.update("""
                INSERT INTO agent_tool_audit (
                    audit_id, tenant_id, owner_id, turn_id, tool_id,
                    source_type, risk_level, outcome, latency_ms, detail, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, account.tenant(), account.name(), turnId, toolId,
                (sourceType == null ? SourceType.BUILTIN : sourceType).name(),
                (riskLevel == null ? RiskLevel.L1 : riskLevel).name(),
                outcome == null ? "OK" : outcome,
                Math.max(0L, latencyMs),
                safeDetail,
                Timestamp.from(clock.instant()));
    }

    List<ToolAuditEntry> listRecentAudits(AgentSettings.Account account, int limit) {
        int clamped = Math.max(1, Math.min(200, limit));
        return db.query("""
                SELECT audit_id, turn_id, tool_id, source_type, risk_level, outcome, latency_ms, detail, created_at
                FROM agent_tool_audit
                WHERE tenant_id = ? AND owner_id = ?
                ORDER BY created_at DESC, audit_id DESC
                LIMIT ?
                """, (rs, i) -> new ToolAuditEntry(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getLong(7), rs.getString(8),
                rs.getTimestamp(9).toInstant()
        ), account.tenant(), account.name(), clamped);
    }

    private static ToolMetadata withEnabled(ToolMetadata m, boolean enabled) {
        return new ToolMetadata(
                m.toolId(), m.displayName(), m.description(), m.parameterSchema(),
                m.sourceType(), m.sourceRef(), m.riskLevel(), m.requiredPermissions(),
                m.timeoutMs(), m.readOnly(), enabled, m.toggleable(), m.assistantTool()
        );
    }
}
