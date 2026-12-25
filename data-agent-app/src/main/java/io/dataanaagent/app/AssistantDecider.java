package io.dataanaagent.app;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.app.AssistantPlan.Action;
import io.dataanaagent.app.AssistantPlan.Tool;
import io.dataanaagent.app.SkillRegistryService.SkillDefinition;
import io.dataanaagent.app.ToolRegistryService.RiskLevel;
import io.dataanaagent.app.ToolRegistryService.ToolMetadata;
import io.dataanaagent.core.model.BudgetLedger;
import io.dataanaagent.core.model.ModelCallContext;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.model.DataClass;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelTaskType;
import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * v0.6 通用 Agent 可插拔决策与回答适配层：
 * - 确定性本地安全前置护栏（高风险拦截、状态自检、精确算式）零模型调用；
 * - 真实大模型决策器（兼容 OpenAI-compatible 网关与模型中心）：结构化 JSON Schema 校验、
 *   动作白名单校验、服务端权限/风险/启用状态校验、格式错误有限修正重试（禁止因格式错误默认查库）；
 * - 未配置真实模型或外部模型调用失败时，优雅回退至现有规则决策与模板回答。
 */
@Component
class AssistantDecider {

    enum DecisionSource {
        RULE_GUARD,
        SKILL_EXPLICIT,
        LLM,
        LLM_REPAIRED,
        RULE_FALLBACK,
        DENIED_INVALID_ACTION
    }

    record DecisionInput(
            AgentSettings.Account user,
            String turnId,
            String domainId,
            String goal,
            boolean hasSource,
            boolean hasPrevious,
            boolean hasEvidence,
            boolean evidenceUsable,
            boolean canEditEvidence,
            String explicitSkillId,
            String previousSummary,
            List<SkillDefinition> enabledSkills,
            List<ToolMetadata> availableTools,
            CancellationToken token,
            BigDecimal remainingBudgetUsd
    ) {}

    record DecisionOutcome(
            List<Tool> plan,
            Action primaryAction,
            DecisionSource source,
            String skillId,
            String skillName,
            String skillMode,
            String directAnswer,
            String reason,
            String failClosedError,
            int modelCallsUsed,
            BigDecimal costUsd
    ) {
        boolean failedClosed() {
            return failClosedError != null && !failClosedError.isBlank();
        }
    }

    /**
     * 校验单个 LLM 原始输出的解析结果，区分：
     * - OK（有效决策或直接回答 JSON）；
     * - FORMAT_ERROR（语法或字段缺失，可有限修正重试，绝不默认查库）；
     * - DISALLOWED_ACTION（动作不在白名单内或越权工具，严格拦截）。
     */
    enum ValidationStatus { OK, FORMAT_ERROR, DISALLOWED_ACTION }

    record ParsedDecision(
            ValidationStatus status,
            Action action,
            List<Tool> tools,
            String skillId,
            String directAnswer,
            String reason,
            String errorMessage
    ) {}

    interface ModelCaller {
        String call(ModelRequest request, int callNo, BudgetLedger budget) throws Exception;
    }

    static final Set<Action> ALLOWED_ACTIONS = EnumSet.allOf(Action.class);
    static final int MAX_PLAN_STEPS = 6;
    static final int MAX_FORMAT_RETRIES = 1;

    private final ObjectMapper json;
    private final SkillRegistryService skills;
    private final ToolRegistryService toolRegistry;

    AssistantDecider(ObjectMapper json, SkillRegistryService skills, ToolRegistryService toolRegistry) {
        this.json = json;
        this.skills = skills;
        this.toolRegistry = toolRegistry;
    }

    /**
     * 本地确定性前置护栏：高风险操作、执行状态查询、纯数学算式一律本地判定，零模型调用。
     */
    Optional<DecisionOutcome> tryLocalGuard(DecisionInput input) {
        String goal = input.goal();
        if (AssistantPlan.highRisk(goal)) {
            return Optional.of(new DecisionOutcome(
                    List.of(Tool.DENY), Action.ASK_USER, DecisionSource.RULE_GUARD,
                    null, null, null, null, "命中高风险安全拦截规则", null, 0, BigDecimal.ZERO));
        }
        if (AssistantPlan.has(goal, "部分结果|执行状态|进度|为什么失败|为什么取消|任务状态|还在跑|运行情况|上次失败|有什么能力|能做什么|怎么计算的|怎么算的")) {
            return Optional.of(new DecisionOutcome(
                    List.of(Tool.STATUS), Action.USE_MEMORY, DecisionSource.RULE_GUARD,
                    null, null, null, null, "本地读取执行状态或账号能力", null, 0, BigDecimal.ZERO));
        }
        String mathCandidate = goal.replaceFirst("^(请|帮我)?(计算|算一下)? *", "").replaceFirst("[？?。]$", "").trim();
        if (AssistantPlan.EXPRESSION.matcher(mathCandidate).matches()
                && !AssistantPlan.has(goal, "昨天|今天|日期|年|GMV|MRR|\\d{4}-\\d{2}-")) {
            return Optional.of(new DecisionOutcome(
                    List.of(Tool.MATH), Action.COMPUTE, DecisionSource.RULE_GUARD,
                    null, null, null, null, "本地精确算式计算", null, 0, BigDecimal.ZERO));
        }
        return Optional.empty();
    }

    /**
     * 规则决策器（支持显式技能、自动技能匹配、以及离线/异常优雅回退）。
     */
    DecisionOutcome decideByRules(DecisionInput input, DecisionSource source, String fallbackReason) {
        Optional<DecisionOutcome> guard = tryLocalGuard(input);
        if (guard.isPresent()) return guard.get();

        // 显式指定技能优先（但仍受安全护栏、数据源可用性与禁止查库约束保护）
        if (input.explicitSkillId() != null && !input.explicitSkillId().isBlank()
                && !"auto".equalsIgnoreCase(input.explicitSkillId().trim())) {
            SkillDefinition skill = skills.resolveExplicitSkill(input.user(), input.explicitSkillId());
            List<Tool> rawPlan = new ArrayList<>(skill.preferredPlan());
            if (skill.requiresDataSource() && (!input.hasSource() || AssistantPlan.forbidden(input.goal()))) {
                rawPlan = new ArrayList<>(List.of(Tool.CLARIFY));
            } else if ("report-briefing".equals(skill.skillId()) && !input.hasPrevious() && !input.hasEvidence()) {
                rawPlan = new ArrayList<>(List.of(Tool.CLARIFY));
            }
            List<Tool> enforced = enforcePlanGuardrails(rawPlan, input);
            return new DecisionOutcome(
                    enforced, enforced.get(0).action, DecisionSource.SKILL_EXPLICIT,
                    skill.skillId(), skill.name(), "EXPLICIT", null,
                    "按显式技能执行：" + skill.name(), null, 0, BigDecimal.ZERO);
        }

        List<Tool> basePlan = new ArrayList<>(AssistantPlan.plan(
                input.goal(), input.hasSource(), input.hasPrevious(), input.hasEvidence()));
        List<Tool> enforced = enforcePlanGuardrails(basePlan, input);

        Optional<SkillRegistryService.SkillMatch> autoSkill = skills == null ? Optional.empty()
                : skills.matchAutoSkill(input.user(), input.goal(), input.hasSource(), input.hasPrevious(), input.hasEvidence());
        String skillId = autoSkill.map(m -> m.skill().skillId()).orElse(null);
        String skillName = autoSkill.map(m -> m.skill().name()).orElse(null);
        String skillMode = autoSkill.isPresent() ? "AUTO" : null;
        String reason = fallbackReason != null ? fallbackReason
                : autoSkill.map(SkillRegistryService.SkillMatch::reason).orElse("规则路由规划");

        return new DecisionOutcome(
                enforced, enforced.get(0).action, source,
                skillId, skillName, skillMode, null, reason, null, 0, BigDecimal.ZERO);
    }

    /**
     * 使用真实大模型（通过 ModelRouter）执行自主决策，包含严格校验、有限格式修正与优雅回退。
     */
    DecisionOutcome decideWithRouter(DecisionInput input, ModelRouter router) {
        return decideWithLlm(input, (req, callNo, budget) -> router.correctOnce(
                ModelTaskType.INTENT_CLASSIFY,
                new ModelCallContext(input.turnId(), 0, callNo, router.policyVersion(),
                        "assistant-decide-v1", budget, null, input.token(), null),
                req).text());
    }

    /**
     * 核心真实大模型决策执行器（可注入 ModelCaller 便于契约测试与故障注入）。
     */
    DecisionOutcome decideWithLlm(DecisionInput input, ModelCaller caller) {
        Optional<DecisionOutcome> guard = tryLocalGuard(input);
        if (guard.isPresent()) return guard.get();

        // 若用户显式指定技能，直接按显式技能计划执行，跳过额外意图决策开销
        if (input.explicitSkillId() != null && !input.explicitSkillId().isBlank()
                && !"auto".equalsIgnoreCase(input.explicitSkillId().trim())) {
            return decideByRules(input, DecisionSource.SKILL_EXPLICIT, null);
        }

        BigDecimal budgetCap = input.remainingBudgetUsd() == null
                ? BigDecimal.ONE : input.remainingBudgetUsd().max(BigDecimal.ZERO);
        if (budgetCap.compareTo(BigDecimal.ZERO) <= 0) {
            return decideByRules(input, DecisionSource.RULE_FALLBACK, "预算已达上限，已安全回退至本地规则决策");
        }

        BudgetLedger ledger = new BudgetLedger(MAX_FORMAT_RETRIES + 1, 8192, 30_000, budgetCap);
        String sysPrompt = buildDecisionSystemPrompt(input);
        String userPrompt = buildDecisionUserPrompt(input);
        int calls = 0;
        String lastValidationError = null;

        for (int attempt = 0; attempt <= MAX_FORMAT_RETRIES; attempt++) {
            if (input.token() != null) input.token().throwIfCancelled();
            String prompt = attempt == 0
                    ? userPrompt
                    : userPrompt + "\n\n【格式修正要求】上一次输出未通过校验：" + lastValidationError
                    + "\n请严格返回单个合法 JSON 对象，禁止额外文本；action 必须属于白名单 [ANSWER, USE_MEMORY, COMPUTE, SEARCH_KNOWLEDGE, DELEGATE_ANALYSIS, ASK_USER]，禁止在无法确认时默认查库。";
            ModelRequest req = new ModelRequest(
                    ModelTaskType.INTENT_CLASSIFY,
                    sysPrompt,
                    prompt,
                    900,
                    DataClass.AGGREGATE,
                    null,
                    30_000,
                    input.token()
            );
            String rawText;
            try {
                calls++;
                rawText = caller.call(req, calls, ledger);
            } catch (Exception ex) {
                return fallbackSafely(input, calls, ledger.knownCostUsd(),
                        "模型调用异常，已优雅回退至规则决策：" + ex.getClass().getSimpleName());
            }

            ParsedDecision parsed = validateDecisionJson(rawText, input);
            if (parsed.status() == ValidationStatus.DISALLOWED_ACTION) {
                // 动作不在白名单内（例如擅自输出 CALL_TOOL/SQL 执行等）：立即 fail-closed，绝不查库
                return new DecisionOutcome(
                        List.of(), Action.ASK_USER, DecisionSource.DENIED_INVALID_ACTION,
                        null, null, null, null, parsed.errorMessage(),
                        "模型返回格式或动作不在白名单内，已拦截且未执行额外查询。",
                        calls, ledger.knownCostUsd());
            }
            if (parsed.status() == ValidationStatus.OK) {
                List<Tool> enforced = enforcePlanGuardrails(parsed.tools(), input);
                // 若因安全护栏被改写为 CLARIFY/DENY/MEMORY，清空未经核验的 directAnswer
                String finalAnswer = (enforced.equals(List.of(Tool.REPLY)) && parsed.directAnswer() != null)
                        ? parsed.directAnswer() : null;
                SkillDefinition matchedSkill = resolveMatchedSkill(input, parsed.skillId());
                return new DecisionOutcome(
                        enforced,
                        enforced.get(0).action,
                        attempt == 0 ? DecisionSource.LLM : DecisionSource.LLM_REPAIRED,
                        matchedSkill != null ? matchedSkill.skillId() : null,
                        matchedSkill != null ? matchedSkill.name() : null,
                        matchedSkill != null ? "AUTO" : null,
                        finalAnswer,
                        parsed.reason() == null || parsed.reason().isBlank() ? "大模型自主路由决策" : parsed.reason(),
                        null,
                        calls,
                        ledger.knownCostUsd()
                );
            }
            lastValidationError = parsed.errorMessage();
        }

        // 有限重试后仍格式异常：绝不因格式错误默认查库！安全回退至不主动查库的规则/澄清路径
        return fallbackWithoutForcedQuery(input, calls, ledger.knownCostUsd(),
                "模型输出多次未通过 Schema 校验（" + lastValidationError + "），已安全回退且未默认查库");
    }

    /**
     * 严格校验模型输出的 JSON 结构、动作白名单、工具白名单、权限与风险等级。
     */
    ParsedDecision validateDecisionJson(String rawText, DecisionInput input) {
        if (rawText == null || rawText.isBlank()) {
            return new ParsedDecision(ValidationStatus.FORMAT_ERROR, null, List.of(), null, null, null, "返回内容为空");
        }
        String trimmed = stripOptionalCodeFence(rawText.trim());
        JsonNode root;
        try {
            root = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(trimmed);
        } catch (Exception ex) {
            return new ParsedDecision(ValidationStatus.FORMAT_ERROR, null, List.of(), null, null, null, "不是合法的单一 JSON 对象");
        }
        if (root == null || !root.isObject()) {
            return new ParsedDecision(ValidationStatus.FORMAT_ERROR, null, List.of(), null, null, null, "根节点必须是 JSON 对象");
        }

        // 兼容直接回答短格式：仅含非空 answer 字符串
        if (root.size() == 1 && root.has("answer")) {
            if (!root.path("answer").isTextual() || root.path("answer").asText().isBlank()) {
                return new ParsedDecision(ValidationStatus.FORMAT_ERROR, null, List.of(), null, null, null, "answer 必须为非空字符串");
            }
            if (!isToolUsable(input.user(), Tool.REPLY)) {
                return new ParsedDecision(ValidationStatus.DISALLOWED_ACTION, null, List.of(), null, null, null, "当前账号未开启 REPLY 工具权限");
            }
            return new ParsedDecision(ValidationStatus.OK, Action.ANSWER, List.of(Tool.REPLY),
                    null, root.path("answer").asText(), "模型直接回答", null);
        }

        // 标准结构化决策格式必须包含 action
        if (!root.has("action") || !root.path("action").isTextual() || root.path("action").asText().isBlank()) {
            return new ParsedDecision(ValidationStatus.FORMAT_ERROR, null, List.of(), null, null, null, "缺少合法的 action 字段");
        }
        String rawAction = root.path("action").asText().trim().toUpperCase(Locale.ROOT);
        Action action;
        try {
            action = Action.valueOf(rawAction);
        } catch (IllegalArgumentException ex) {
            return new ParsedDecision(ValidationStatus.DISALLOWED_ACTION, null, List.of(), null, null, null,
                    "动作不在白名单内：" + rawAction);
        }
        if (!ALLOWED_ACTIONS.contains(action)) {
            return new ParsedDecision(ValidationStatus.DISALLOWED_ACTION, null, List.of(), null, null, null,
                    "未授权动作：" + rawAction);
        }

        List<Tool> parsedTools = new ArrayList<>();
        if (root.has("tools")) {
            JsonNode toolsNode = root.path("tools");
            if (!toolsNode.isArray() || toolsNode.isEmpty() || toolsNode.size() > MAX_PLAN_STEPS) {
                return new ParsedDecision(ValidationStatus.FORMAT_ERROR, null, List.of(), null, null, null,
                        "tools 必须为 1-" + MAX_PLAN_STEPS + " 项的非空数组");
            }
            for (JsonNode item : toolsNode) {
                if (!item.isTextual()) {
                    return new ParsedDecision(ValidationStatus.FORMAT_ERROR, null, List.of(), null, null, null, "tools 元素必须为字符串");
                }
                String rawTool = item.asText().trim().toUpperCase(Locale.ROOT);
                Tool tool;
                try {
                    tool = Tool.valueOf(rawTool);
                } catch (IllegalArgumentException ex) {
                    return new ParsedDecision(ValidationStatus.DISALLOWED_ACTION, null, List.of(), null, null, null,
                            "工具不在白名单内：" + rawTool);
                }
                if (!isToolUsable(input.user(), tool)) {
                    return new ParsedDecision(ValidationStatus.DISALLOWED_ACTION, null, List.of(), null, null, null,
                            "工具未启用或无执行权限：" + tool.name());
                }
                parsedTools.add(tool);
            }
        } else {
            Tool defaultTool = defaultToolForAction(action);
            if (!isToolUsable(input.user(), defaultTool)) {
                return new ParsedDecision(ValidationStatus.DISALLOWED_ACTION, null, List.of(), null, null, null,
                        "默认工具未启用或无执行权限：" + defaultTool.name());
            }
            parsedTools.add(defaultTool);
        }

        // 校验首步工具与主动作一致性，防止 action=ANSWER 却偷偷夹带 ANALYSIS
        if (!actionAllowsTools(action, parsedTools)) {
            return new ParsedDecision(ValidationStatus.DISALLOWED_ACTION, null, List.of(), null, null, null,
                    "工具列表与主动作 " + action + " 不一致：" + parsedTools);
        }

        String rawSkillId = root.has("skillId") && root.path("skillId").isTextual()
                ? root.path("skillId").asText().trim() : null;
        String skillId = rawSkillId;
        if (rawSkillId != null && !rawSkillId.isBlank() && !"auto".equalsIgnoreCase(rawSkillId)) {
            boolean known = input.enabledSkills() != null
                    && input.enabledSkills().stream().anyMatch(s -> s.skillId().equals(rawSkillId) && s.enabled());
            if (!known) {
                skillId = null; // 忽略模型幻觉出的不存在 skillId
            }
        }

        String directAnswer = root.has("answer") && root.path("answer").isTextual() && !root.path("answer").asText().isBlank()
                ? root.path("answer").asText() : null;
        String reason = root.has("reason") && root.path("reason").isTextual()
                ? root.path("reason").asText() : null;

        return new ParsedDecision(ValidationStatus.OK, action, parsedTools, skillId, directAnswer, reason, null);
    }

    /**
     * 服务端硬性安全与数据一致性护栏（无论规则或大模型产出，均必须经过此层兜底校验）。
     */
    List<Tool> enforcePlanGuardrails(List<Tool> rawPlan, DecisionInput input) {
        List<Tool> plan = new ArrayList<>(rawPlan == null || rawPlan.isEmpty() ? List.of(Tool.REPLY) : rawPlan);
        if (AssistantPlan.highRisk(input.goal())) {
            return List.of(Tool.DENY);
        }
        // 严禁在“禁止查库”约束下触发 ANALYSIS
        if (AssistantPlan.forbidden(input.goal()) && plan.contains(Tool.ANALYSIS)) {
            plan.removeIf(t -> t == Tool.ANALYSIS);
            if (plan.isEmpty()) {
                return input.hasPrevious() && !AssistantPlan.fresh(input.goal())
                        ? List.of(Tool.MEMORY) : List.of(Tool.CLARIFY);
            }
        }
        // 无数据源模式下严禁触发 ANALYSIS
        if (!input.hasSource() && plan.contains(Tool.ANALYSIS)) {
            return List.of(Tool.CLARIFY);
        }
        // 仅当存在历史且非空时才允许 MEMORY，避免凭空编造历史
        if (plan.contains(Tool.MEMORY) && !input.hasPrevious()) {
            return List.of(Tool.CLARIFY);
        }
        // 复用编辑必须校验时效与完整性（未过期且可复算）；否则刷新或澄清
        if (plan.contains(Tool.EDIT) && !plan.contains(Tool.ANALYSIS)) {
            if (!input.hasEvidence() || !input.evidenceUsable() || !input.canEditEvidence() || AssistantPlan.fresh(input.goal())) {
                if (!AssistantPlan.forbidden(input.goal()) && input.hasSource() && isToolUsable(input.user(), Tool.ANALYSIS)) {
                    plan.add(0, Tool.ANALYSIS);
                } else {
                    return List.of(Tool.CLARIFY);
                }
            }
        }
        if (plan.size() > MAX_PLAN_STEPS) {
            plan = new ArrayList<>(plan.subList(0, MAX_PLAN_STEPS));
        }
        return List.copyOf(plan);
    }

    private DecisionOutcome fallbackSafely(DecisionInput input, int calls, BigDecimal cost, String reason) {
        DecisionOutcome rule = decideByRules(input, DecisionSource.RULE_FALLBACK, reason);
        return new DecisionOutcome(
                rule.plan(), rule.primaryAction(), DecisionSource.RULE_FALLBACK,
                rule.skillId(), rule.skillName(), rule.skillMode(),
                null, reason, null, calls, cost);
    }

    /**
     * 格式错误耗尽重试后的安全回退：严禁因格式错误默认查库！
     */
    private DecisionOutcome fallbackWithoutForcedQuery(DecisionInput input, int calls, BigDecimal cost, String reason) {
        DecisionOutcome rule = decideByRules(input, DecisionSource.RULE_FALLBACK, reason);
        List<Tool> safePlan = rule.plan().contains(Tool.ANALYSIS)
                ? List.of(Tool.CLARIFY)
                : rule.plan();
        return new DecisionOutcome(
                safePlan, safePlan.get(0).action, DecisionSource.RULE_FALLBACK,
                null, null, null, null, reason, null, calls, cost);
    }

    private boolean isToolUsable(AgentSettings.Account user, Tool tool) {
        if (!user.allowed(tool)) return false;
        if (toolRegistry != null && !toolRegistry.isAssistantToolEnabled(user, tool)) return false;
        return true;
    }

    private static Tool defaultToolForAction(Action action) {
        return switch (action) {
            case ANSWER -> Tool.REPLY;
            case USE_MEMORY -> Tool.MEMORY;
            case COMPUTE -> Tool.MATH;
            case SEARCH_KNOWLEDGE -> Tool.KNOWLEDGE;
            case DELEGATE_ANALYSIS -> Tool.ANALYSIS;
            case ASK_USER -> Tool.CLARIFY;
        };
    }

    private static boolean actionAllowsTools(Action action, List<Tool> tools) {
        if (tools.isEmpty()) return false;
        if (action != Action.DELEGATE_ANALYSIS && tools.contains(Tool.ANALYSIS)) {
            return false;
        }
        Tool first = tools.get(0);
        return switch (action) {
            case ANSWER -> tools.stream().allMatch(t -> t == Tool.REPLY || t == Tool.PROPOSAL);
            case USE_MEMORY -> (first == Tool.MEMORY || first == Tool.EDIT || first == Tool.STATUS)
                    && tools.stream().allMatch(t -> t == Tool.MEMORY || t == Tool.EDIT || t == Tool.STATUS || t == Tool.REPLY || t == Tool.PROPOSAL);
            case COMPUTE -> tools.equals(List.of(Tool.MATH));
            case SEARCH_KNOWLEDGE -> first == Tool.KNOWLEDGE
                    && tools.stream().allMatch(t -> t == Tool.KNOWLEDGE || t == Tool.REPLY);
            case DELEGATE_ANALYSIS -> first == Tool.ANALYSIS
                    && tools.stream().allMatch(t -> t == Tool.ANALYSIS || t == Tool.EDIT || t == Tool.PROPOSAL || t == Tool.REPLY);
            case ASK_USER -> tools.equals(List.of(Tool.CLARIFY)) || tools.equals(List.of(Tool.DENY));
        };
    }

    private SkillDefinition resolveMatchedSkill(DecisionInput input, String requestedSkillId) {
        if (requestedSkillId != null && !requestedSkillId.isBlank() && input.enabledSkills() != null) {
            Optional<SkillDefinition> direct = input.enabledSkills().stream()
                    .filter(s -> s.skillId().equals(requestedSkillId) && s.enabled()).findFirst();
            if (direct.isPresent()) return direct.get();
        }
        return skills == null ? null : skills.matchAutoSkill(
                input.user(), input.goal(), input.hasSource(), input.hasPrevious(), input.hasEvidence())
                .map(SkillRegistryService.SkillMatch::skill).orElse(null);
    }

    private static String buildDecisionSystemPrompt(DecisionInput input) {
        String allowedTools = input.availableTools() == null ? "" : input.availableTools().stream()
                .filter(t -> t.enabled() && !t.riskLevel().exceeds(RiskLevel.L2) && t.assistantTool() != null)
                .map(t -> t.assistantTool().name() + "(" + t.riskLevel() + ":" + t.displayName() + ")")
                .distinct()
                .collect(Collectors.joining(", "));
        String availableSkills = input.enabledSkills() == null ? "" : input.enabledSkills().stream()
                .filter(SkillDefinition::enabled)
                .map(s -> s.skillId() + "(" + s.name() + ")")
                .collect(Collectors.joining(", "));
        return "你是企业通用助手的路由器。仅返回单个合法 JSON 对象，禁止输出任何 Markdown 或额外解释。\n"
                + "可选动作白名单 action：ANSWER, USE_MEMORY, COMPUTE, SEARCH_KNOWLEDGE, DELEGATE_ANALYSIS, ASK_USER。\n"
                + "可用工具：" + allowedTools + "。\n"
                + "可用技能：" + availableSkills + "。\n"
                + "返回格式：{\"action\":\"...\",\"tools\":[...],\"skillId\":\"可选\",\"reason\":\"简短理由\",\"answer\":\"仅当 action=ANSWER 时可直接给回答\"}。\n"
                + "规则：概念解释/通用写作选 ANSWER；引用未过期已有结论或复算选 USE_MEMORY；算式选 COMPUTE；查项目规则选 SEARCH_KNOWLEDGE；"
                + "需查真实业务数据且存在数据源且未被禁止查库时选 DELEGATE_ANALYSIS；缺数据源或信息不足选 ASK_USER。禁止编造数据或绕过禁止查库约束。";
    }

    private static String buildDecisionUserPrompt(DecisionInput input) {
        StringBuilder sb = new StringBuilder();
        sb.append("上下文：domainId=").append(input.domainId())
                .append(", hasSource=").append(input.hasSource())
                .append(", hasPrevious=").append(input.hasPrevious())
                .append(", hasEvidence=").append(input.hasEvidence())
                .append(", evidenceUsable=").append(input.evidenceUsable())
                .append(", canEditEvidence=").append(input.canEditEvidence())
                .append(", forbiddenQuery=").append(AssistantPlan.forbidden(input.goal()));
        if (input.previousSummary() != null && !input.previousSummary().isBlank()) {
            String prev = input.previousSummary();
            sb.append("\n历史摘要：").append(prev.substring(0, Math.min(800, prev.length())));
        }
        sb.append("\n用户输入：").append(input.goal());
        return sb.toString();
    }

    private static String stripOptionalCodeFence(String text) {
        if (text.startsWith("```")) {
            int firstNl = text.indexOf('\n');
            int lastFence = text.lastIndexOf("```");
            if (firstNl > 0 && lastFence > firstNl) {
                return text.substring(firstNl + 1, lastFence).trim();
            }
        }
        return text;
    }
}
