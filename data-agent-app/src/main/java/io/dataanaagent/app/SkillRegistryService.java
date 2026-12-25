package io.dataanaagent.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.app.ToolRegistryService.RiskLevel;
import io.dataanaagent.app.ToolRegistryService.SourceType;
import io.dataanaagent.app.ToolRegistryService.ToolMetadata;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 技能注册表与启停管理服务（v0.7）：
 * - 提供标准 Skill 清单契约（ID、名称、简介、适用场景、执行步骤、依赖工具、输入输出契约、权限与启用状态）；
 * - 内置通用经营分析、波动归因、报告整理、方案文案与口径问答技能（零业务硬编码）；
 * - 支持自动匹配与用户显式指定技能执行，并按租户与所有者隔离自定义技能和启停状态。
 */
@Service
class SkillRegistryService {

    record SkillDefinition(
            String skillId,
            String name,
            String summary,
            List<String> applicableScenarios,
            List<String> triggerKeywords,
            List<String> steps,
            List<String> requiredTools,
            List<AssistantPlan.Tool> preferredPlan,
            Map<String, Object> inputContract,
            Map<String, Object> outputContract,
            List<String> requiredPermissions,
            RiskLevel riskLevel,
            boolean requiresDataSource,
            boolean builtin,
            boolean enabled
    ) {}

    record CreateSkillRequest(
            String skillId,
            String name,
            String summary,
            List<String> applicableScenarios,
            List<String> triggerKeywords,
            List<String> steps,
            List<String> requiredTools,
            List<String> preferredPlan,
            Boolean requiresDataSource
    ) {}

    record SkillMatch(SkillDefinition skill, String mode, String reason) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ToolRegistryService toolRegistry;
    private final Clock clock;
    private final List<SkillDefinition> builtinSkills;

    SkillRegistryService(JdbcTemplate db, ObjectMapper json, ToolRegistryService toolRegistry, Clock clock) {
        this.db = db;
        this.json = json;
        this.toolRegistry = toolRegistry;
        this.clock = clock;
        this.builtinSkills = buildBuiltinSkills();
    }

    private static List<SkillDefinition> buildBuiltinSkills() {
        return List.of(
                new SkillDefinition(
                        "business-analysis",
                        "经营指标分析",
                        "针对选定数据源执行只读指标查询与多维结构汇总，生成带证据卡和 SQL 的可核验分析报告。",
                        List.of("核心指标统计", "周期对比与趋势梳理", "多维度结构拆解"),
                        List.of("统计", "分析", "销售额", "流水", "GMV", "MRR", "活跃", "趋势", "同比", "环比", "充值"),
                        List.of(
                                "校验数据源访问权限与只读安全约束",
                                "执行受控只读 SQL 聚合查询并收集完整证据卡",
                                "提炼核心结论并附上可核验数据口径与来源引用"
                        ),
                        List.of("builtin.analysis", "builtin.sql.query"),
                        List.of(AssistantPlan.Tool.ANALYSIS),
                        Map.of("domainId", "string（非 general 数据源）", "goal", "string（分析目标与时间范围）"),
                        Map.of("report", "StructuredReport（含证据卡、图表建议与只读 SQL）"),
                        List.of("assistant:ANALYSIS"),
                        RiskLevel.L2,
                        true,
                        true,
                        true
                ),
                new SkillDefinition(
                        "metric-diagnosis",
                        "指标波动归因",
                        "聚焦指标上涨或下滑原因，先取数拆解主驱动维度，再复核关键占比与数据缺口。",
                        List.of("指标异常下降排查", "区域/渠道/套餐贡献度拆解", "对比基期差异归因"),
                        List.of("为什么下降", "归因", "变化最大", "异常", "波动", "影响", "拆解", "对比"),
                        List.of(
                                "定位基期与本期对比口径，校验可用维度字段",
                                "执行只读多维拆解查询并量化各维度贡献占比",
                                "汇总主驱动因素、标注数据缺口与后续排查建议"
                        ),
                        List.of("builtin.analysis", "builtin.sql.query"),
                        List.of(AssistantPlan.Tool.ANALYSIS),
                        Map.of("domainId", "string（数据源 ID）", "goal", "string（波动指标与对比周期）"),
                        Map.of("report", "StructuredReport（含贡献度归因结论与证据卡）"),
                        List.of("assistant:ANALYSIS"),
                        RiskLevel.L2,
                        true,
                        true,
                        true
                ),
                new SkillDefinition(
                        "report-briefing",
                        "数据解读与汇报整理",
                        "直接复用当前会话已核验的分析结论与历史报告，整理成管理层摘要或 Markdown 汇报，不重复查库。",
                        List.of("复盘已有分析结论", "生成高管汇报摘要", "将长报告精简为要点清单"),
                        List.of("总结", "汇报", "简报", "提炼", "整理", "markdown", "刚才的结论", "复盘"),
                        List.of(
                                "读取同会话已有轮次的结论与证据引用",
                                "检查数据完整性与非实时说明，禁止编造新数值",
                                "按结论先行结构输出可导出的汇报文本"
                        ),
                        List.of("builtin.memory", "builtin.reply"),
                        List.of(AssistantPlan.Tool.MEMORY, AssistantPlan.Tool.REPLY),
                        Map.of("replyToTurnId", "string（可选，引用已有轮次）", "goal", "string（整理或精简要求）"),
                        Map.of("summary", "string（结构化汇报文本与来源引用）"),
                        List.of("assistant:MEMORY", "assistant:REPLY"),
                        RiskLevel.L1,
                        false,
                        true,
                        true
                ),
                new SkillDefinition(
                        "copywriting-draft",
                        "方案策划与文案起草",
                        "起草通用活动方案、正式公告、通知文案或润色改写，支持结合已有分析结论联动生成。",
                        List.of("活动策划与节奏规划", "公告/通知/推送文案起草", "文风润色与篇幅精简"),
                        List.of("公告", "文案", "方案", "策划", "推送", "草稿", "润色", "改写"),
                        List.of(
                                "识别受众、目标与核心诉求",
                                "整理结构化方案框架或文案要点（不执行外部发送）",
                                "输出清晰可编辑的草稿文本并标注待确认项"
                        ),
                        List.of("builtin.proposal", "builtin.reply"),
                        List.of(AssistantPlan.Tool.REPLY),
                        Map.of("goal", "string（主题、受众或改写要求）"),
                        Map.of("draft", "string（方案或文案草稿）"),
                        List.of("assistant:REPLY"),
                        RiskLevel.L1,
                        false,
                        true,
                        true
                ),
                new SkillDefinition(
                        "knowledge-qa",
                        "业务口径与规则问答",
                        "检索个人、项目与企业公共知识库以及项目文档，给出带版本与章节定位的可追溯解答。",
                        List.of("查询企业制度与流程", "检索项目指标口径", "核对规范与统计边界"),
                        List.of("知识库", "业务口径", "规则", "制度", "玩法", "指标定义", "手册", "规范"),
                        List.of(
                                "按租户与作用域执行 BM25 + 语义混合检索",
                                "提取命中分块的文档名、版本、章节路径与位置标签",
                                "如未命中规则则明确提示无法确认，禁止杜撰"
                        ),
                        List.of("builtin.knowledge", "builtin.kb.search"),
                        List.of(AssistantPlan.Tool.KNOWLEDGE),
                        Map.of("domainId", "string（项目 ID）", "goal", "string（规则或口径问题）"),
                        Map.of("answer", "string（命中文档与可追溯引用）"),
                        List.of("assistant:KNOWLEDGE"),
                        RiskLevel.L1,
                        false,
                        true,
                        true
                ),
                new SkillDefinition(
                        "document-file-assistant",
                        "文档解读与表格处理",
                        "读取已上传的文档或 CSV/Excel 表格，提炼核心要点、输出列统计摘要并支持导出成果文件。",
                        List.of("上传文档要点提炼", "CSV/Excel 表格统计概览", "结合附件起草汇报与导出"),
                        List.of("文档", "附件", "文件", "表格", "excel", "csv", "xlsx", "pdf", "docx"),
                        List.of(
                                "安全校验并读取用户已上传的文档分块或表格画像",
                                "核验字段类型、行数与数值统计（禁止编造数字）",
                                "整理可读摘要并保留源文件与行号/章节引用"
                        ),
                        List.of("builtin.file.read", "builtin.kb.search", "builtin.file.export"),
                        List.of(AssistantPlan.Tool.KNOWLEDGE, AssistantPlan.Tool.REPLY),
                        Map.of("fileIds", "string[]（已上传文件 ID，可选）", "goal", "string（解读或统计需求）"),
                        Map.of("summary", "string（结构化解读与可追溯引用）"),
                        List.of("assistant:KNOWLEDGE", "assistant:REPLY"),
                        RiskLevel.L1,
                        false,
                        true,
                        true
                )
        );
    }

    List<SkillDefinition> listSkills(AgentSettings.Account account) {
        Map<String, Boolean> builtinEnabled = new HashMap<>();
        List<SkillDefinition> custom = new ArrayList<>();
        db.query("""
                SELECT skill_id, builtin, enabled, payload_json
                FROM agent_skill_config
                WHERE tenant_id = ? AND owner_id = ?
                ORDER BY created_at ASC
                """, rs -> {
            String id = rs.getString(1);
            boolean isBuiltin = rs.getBoolean(2);
            boolean enabled = rs.getBoolean(3);
            if (isBuiltin) {
                builtinEnabled.put(id, enabled);
            } else {
                SkillDefinition def = readSkillPayload(rs.getString(4));
                if (def != null) custom.add(withEnabled(def, enabled));
            }
        }, account.tenant(), account.name());

        List<SkillDefinition> result = new ArrayList<>();
        for (SkillDefinition b : builtinSkills) {
            boolean enabled = builtinEnabled.getOrDefault(b.skillId(), b.enabled()) && isPermitted(account, b);
            result.add(withEnabled(b, enabled));
        }
        for (SkillDefinition c : custom) {
            result.add(withEnabled(c, c.enabled() && isPermitted(account, c)));
        }
        return result;
    }

    Optional<SkillDefinition> findSkill(AgentSettings.Account account, String skillId) {
        if (skillId == null || skillId.isBlank() || "auto".equalsIgnoreCase(skillId.trim())) {
            return Optional.empty();
        }
        String normalized = skillId.trim();
        return listSkills(account).stream().filter(s -> s.skillId().equals(normalized)).findFirst();
    }

    SkillDefinition toggleSkill(AgentSettings.Account account, String skillId, boolean enabled) {
        SkillDefinition existing = findSkill(account, skillId)
                .orElseThrow(() -> new NoSuchElementException("未找到技能：" + skillId));
        if (enabled && !isPermitted(account, existing)) {
            throw new SecurityException("当前账号缺少启用该技能所需的工具权限：" + skillId);
        }
        Timestamp now = Timestamp.from(clock.instant());
        SkillDefinition updated = withEnabled(existing, enabled);
        db.update("""
                MERGE INTO agent_skill_config (
                    skill_id, tenant_id, owner_id, name, summary, builtin, enabled, payload_json, created_at, updated_at
                ) KEY (tenant_id, owner_id, skill_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                updated.skillId(), account.tenant(), account.name(),
                updated.name(), updated.summary(), updated.builtin(), enabled,
                writeJson(updated), now, now);
        return updated;
    }

    SkillDefinition createCustomSkill(AgentSettings.Account account, CreateSkillRequest req) {
        if (req == null) throw new IllegalArgumentException("请求体不能为空");
        String id = req.skillId() == null ? "" : req.skillId().trim().toLowerCase(Locale.ROOT);
        if (!id.matches("[a-z0-9][a-z0-9_-]{1,48}")) {
            throw new IllegalArgumentException("技能 ID 仅允许 2-49 位小写字母、数字、连字符或下划线");
        }
        if (builtinSkills.stream().anyMatch(s -> s.skillId().equals(id)) || findSkill(account, id).isPresent()) {
            throw new IllegalArgumentException("技能 ID 已存在：" + id);
        }
        if (req.name() == null || req.name().isBlank()) throw new IllegalArgumentException("技能名称不能为空");
        if (req.summary() == null || req.summary().isBlank()) throw new IllegalArgumentException("技能简介不能为空");

        List<AssistantPlan.Tool> plan = new ArrayList<>();
        if (req.preferredPlan() != null && !req.preferredPlan().isEmpty()) {
            for (String raw : req.preferredPlan()) {
                AssistantPlan.Tool tool = parseAllowedPlanTool(raw);
                if (!plan.contains(tool)) plan.add(tool);
            }
        }
        if (plan.isEmpty()) {
            plan.add(Boolean.TRUE.equals(req.requiresDataSource())
                    ? AssistantPlan.Tool.ANALYSIS : AssistantPlan.Tool.REPLY);
        }
        List<String> reqTools = (req.requiredTools() == null || req.requiredTools().isEmpty())
                ? plan.stream().map(ToolRegistryService::builtinToolId).toList()
                : req.requiredTools().stream().filter(s -> s != null && !s.isBlank()).map(String::trim).toList();
        boolean needsDs = Boolean.TRUE.equals(req.requiresDataSource()) || plan.contains(AssistantPlan.Tool.ANALYSIS);
        RiskLevel risk = plan.contains(AssistantPlan.Tool.ANALYSIS) ? RiskLevel.L2 : RiskLevel.L1;

        SkillDefinition def = new SkillDefinition(
                id,
                req.name().trim(),
                req.summary().trim(),
                cleanList(req.applicableScenarios(), List.of("自定义通用任务")),
                cleanList(req.triggerKeywords(), List.of()),
                cleanList(req.steps(), List.of("按技能指引完成任务并输出可核验结果")),
                reqTools,
                plan,
                Map.of("goal", "string"),
                Map.of("result", "string"),
                plan.stream().map(t -> "assistant:" + t.name()).toList(),
                risk,
                needsDs,
                false,
                true
        );
        if (!isPermitted(account, def)) {
            throw new SecurityException("当前账号缺少该自定义技能所需的工具权限");
        }
        Timestamp now = Timestamp.from(clock.instant());
        db.update("""
                INSERT INTO agent_skill_config (
                    skill_id, tenant_id, owner_id, name, summary, builtin, enabled, payload_json, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                def.skillId(), account.tenant(), account.name(),
                def.name(), def.summary(), false, true,
                writeJson(def), now, now);
        return def;
    }

    void deleteCustomSkill(AgentSettings.Account account, String skillId) {
        SkillDefinition existing = findSkill(account, skillId)
                .orElseThrow(() -> new NoSuchElementException("未找到技能：" + skillId));
        if (existing.builtin()) {
            throw new IllegalArgumentException("内置技能不允许删除，可通过停用开关关闭");
        }
        db.update("DELETE FROM agent_skill_config WHERE tenant_id = ? AND owner_id = ? AND skill_id = ? AND builtin = FALSE",
                account.tenant(), account.name(), skillId);
    }

    /**
     * 显式指定技能时的服务端严格校验（存在性、启用状态、工具权限与启停检查）。
     */
    SkillDefinition resolveExplicitSkill(AgentSettings.Account account, String skillId) {
        SkillDefinition skill = findSkill(account, skillId)
                .orElseThrow(() -> new IllegalArgumentException("未找到指定技能：" + skillId));
        if (!skill.enabled()) {
            throw new IllegalArgumentException("技能已停用，无法执行：" + skill.name());
        }
        for (AssistantPlan.Tool t : skill.preferredPlan()) {
            if (!toolRegistry.isAssistantToolEnabled(account, t)) {
                throw new SecurityException("技能依赖工具未启用或无权限：" + ToolRegistryService.builtinToolId(t));
            }
        }
        return skill;
    }

    /**
     * 根据当前用户目标、上下文和已启用技能自动匹配最合适的 Skill。
     */
    Optional<SkillMatch> matchAutoSkill(AgentSettings.Account account, String goal,
                                        boolean hasSource, boolean hasPrevious, boolean hasEvidence) {
        if (goal == null || goal.isBlank() || AssistantPlan.highRisk(goal)) {
            return Optional.empty();
        }
        String lower = goal.toLowerCase(Locale.ROOT);
        SkillDefinition best = null;
        int bestScore = 0;
        String bestHit = "";

        for (SkillDefinition skill : listSkills(account)) {
            if (!skill.enabled()) continue;
            if (skill.requiresDataSource() && (!hasSource || AssistantPlan.forbidden(goal))) continue;
            if ("report-briefing".equals(skill.skillId()) && !hasPrevious && !hasEvidence) continue;
            int score = 0;
            String hit = "";
            for (String kw : skill.triggerKeywords()) {
                if (kw != null && !kw.isBlank() && lower.contains(kw.toLowerCase(Locale.ROOT))) {
                    score += kw.length() >= 3 ? 3 : 2;
                    if (hit.isEmpty()) hit = kw;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                best = skill;
                bestHit = hit;
            }
        }
        if (best == null || bestScore <= 0) return Optional.empty();
        return Optional.of(new SkillMatch(best, "AUTO", "匹配关键词：" + bestHit));
    }

    /**
     * 将技能暴露为统一工具注册表中的 SKILL 来源条目，便于统一检索与治理。
     */
    List<ToolMetadata> asToolMetadata(AgentSettings.Account account) {
        return listSkills(account).stream().map(s -> new ToolMetadata(
                "skill." + s.skillId(),
                "技能 · " + s.name(),
                s.summary(),
                Map.of("type", "object", "properties", s.inputContract(), "required", List.of()),
                SourceType.SKILL,
                s.skillId(),
                s.riskLevel(),
                s.requiredPermissions(),
                s.requiresDataSource() ? 120_000 : 30_000,
                true,
                s.enabled(),
                false,
                s.preferredPlan().isEmpty() ? AssistantPlan.Tool.REPLY : s.preferredPlan().get(0)
        )).toList();
    }

    private boolean isPermitted(AgentSettings.Account account, SkillDefinition skill) {
        return skill.preferredPlan().stream().allMatch(account::allowed);
    }

    private static AssistantPlan.Tool parseAllowedPlanTool(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("计划工具不能为空");
        AssistantPlan.Tool t = AssistantPlan.Tool.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        if (t == AssistantPlan.Tool.DENY) throw new IllegalArgumentException("技能计划不能直接指定 DENY");
        return t;
    }

    private static List<String> cleanList(List<String> input, List<String> fallback) {
        if (input == null) return fallback;
        List<String> cleaned = input.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).toList();
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    private static SkillDefinition withEnabled(SkillDefinition s, boolean enabled) {
        return new SkillDefinition(
                s.skillId(), s.name(), s.summary(), s.applicableScenarios(), s.triggerKeywords(),
                s.steps(), s.requiredTools(), s.preferredPlan(), s.inputContract(), s.outputContract(),
                s.requiredPermissions(), s.riskLevel(), s.requiresDataSource(), s.builtin(), enabled
        );
    }

    private SkillDefinition readSkillPayload(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return json.readValue(raw, SkillDefinition.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private String writeJson(Object obj) {
        try {
            return json.writeValueAsString(obj);
        } catch (Exception ex) {
            throw new IllegalStateException("技能配置序列化失败", ex);
        }
    }
}
