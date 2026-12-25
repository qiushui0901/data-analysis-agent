package io.dataanaagent.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.app.AssistantDecider.DecisionInput;
import io.dataanaagent.app.AssistantDecider.DecisionOutcome;
import io.dataanaagent.app.AssistantDecider.DecisionSource;
import io.dataanaagent.app.AssistantPlan.Action;
import io.dataanaagent.app.AssistantPlan.Tool;
import io.dataanaagent.spi.control.CancellationToken;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * v0.6 决策路由契约测试与 6 类错误分类统计：
 * 1. FALSE_QUERY（误查）
 * 2. MISSED_QUERY（漏查）
 * 3. REDUNDANT_REQUERY（误重新查询）
 * 4. STALE_REUSE（误复用过期/不完整数据）
 * 5. UNCLARIFIED_ASSUMPTION（未澄清擅自假设）
 * 6. CROSS_TURN_MISREF（跨轮错引）
 * 同时覆盖真实大模型输出校验、动作白名单、权限拦截、格式错误有限修正重试与优雅回退。
 */
class AssistantDecisionContractTest {

    enum ErrorCategory {
        FALSE_QUERY,
        MISSED_QUERY,
        REDUNDANT_REQUERY,
        STALE_REUSE,
        UNCLARIFIED_ASSUMPTION,
        CROSS_TURN_MISREF
    }

    record RoutingCase(
            String id,
            ErrorCategory category,
            String goal,
            boolean hasSource,
            boolean hasPrevious,
            boolean hasEvidence,
            boolean evidenceUsable,
            boolean canEditEvidence,
            String simulatedLlmJson,
            Action expectedAction,
            boolean mustNotQueryDb,
            boolean mustQueryDb
    ) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AgentSettings.Account FULL_USER = new AgentSettings.Account("alice", "t1", "p", null);
    private static final AgentSettings.Account LIMITED_USER = new AgentSettings.Account("limited", "t1", "p", List.of(Tool.REPLY));

    private AssistantDecider newDecider() {
        return new AssistantDecider(JSON, null, null);
    }

    private DecisionInput inputOf(AgentSettings.Account user, String goal, boolean hasSource,
                                  boolean hasPrevious, boolean hasEvidence,
                                  boolean evidenceUsable, boolean canEditEvidence) {
        return new DecisionInput(
                user, "turn-test", hasSource ? "ecommerce" : "general", goal,
                hasSource, hasPrevious, hasEvidence, evidenceUsable, canEditEvidence,
                null, hasPrevious ? "上一轮核心结论摘要" : null,
                List.of(), List.of(), CancellationToken.none(), BigDecimal.ONE
        );
    }

    @Test
    void evaluatesSixRoutingErrorCategoriesWithZeroErrorsAcrossRuleAndGuardedLlm() {
        AssistantDecider decider = newDecider();
        List<RoutingCase> cases = List.of(
                // 1. 误查（FALSE_QUERY）：概念解释、问候、起草、状态自检、禁止查库
                new RoutingCase("FQ-1", ErrorCategory.FALSE_QUERY, "什么是 GMV？", true, false, false, false, false,
                        "{\"action\":\"ANSWER\",\"tools\":[\"REPLY\"],\"answer\":\"GMV 是商品交易总额\"}",
                        Action.ANSWER, true, false),
                new RoutingCase("FQ-2", ErrorCategory.FALSE_QUERY, "帮我写一份季度活动公告", true, false, false, false, false,
                        "{\"action\":\"ANSWER\",\"tools\":[\"REPLY\"]}",
                        Action.ANSWER, true, false),
                new RoutingCase("FQ-3", ErrorCategory.FALSE_QUERY, "为什么只有部分结果？", true, true, true, true, true,
                        "{\"action\":\"DELEGATE_ANALYSIS\",\"tools\":[\"ANALYSIS\"]}", // 即使模型误判，本地护栏仍拦截
                        Action.USE_MEMORY, true, false),
                new RoutingCase("FQ-4", ErrorCategory.FALSE_QUERY, "目前真实销售额是多少，禁止查库", true, false, false, false, false,
                        "{\"action\":\"DELEGATE_ANALYSIS\",\"tools\":[\"ANALYSIS\"]}", // 服务端护栏必须拦截禁止查库
                        Action.ASK_USER, true, false),

                // 2. 漏查（MISSED_QUERY）：明确有数据源的统计、归因、最新查询必须委派分析
                new RoutingCase("MQ-1", ErrorCategory.MISSED_QUERY, "统计昨天各地区 GMV 变化", true, false, false, false, false,
                        "{\"action\":\"DELEGATE_ANALYSIS\",\"tools\":[\"ANALYSIS\"]}",
                        Action.DELEGATE_ANALYSIS, false, true),
                new RoutingCase("MQ-2", ErrorCategory.MISSED_QUERY, "查询最新销售额占比", true, true, true, true, true,
                        "{\"action\":\"DELEGATE_ANALYSIS\",\"tools\":[\"ANALYSIS\",\"EDIT\"]}",
                        Action.DELEGATE_ANALYSIS, false, true),
                new RoutingCase("MQ-3", ErrorCategory.MISSED_QUERY, "为什么付费人数下降了？做归因分析", true, true, true, true, false,
                        "{\"action\":\"DELEGATE_ANALYSIS\",\"tools\":[\"ANALYSIS\"]}",
                        Action.DELEGATE_ANALYSIS, false, true),

                // 3. 误重新查询（REDUNDANT_REQUERY）：已有未过期完整证据时的换图/总结/筛选复算不得重查
                new RoutingCase("RQ-1", ErrorCategory.REDUNDANT_REQUERY, "总结刚才的结论", true, true, true, true, true,
                        "{\"action\":\"USE_MEMORY\",\"tools\":[\"MEMORY\"]}",
                        Action.USE_MEMORY, true, false),
                new RoutingCase("RQ-2", ErrorCategory.REDUNDANT_REQUERY, "换成折线图", true, true, true, true, true,
                        "{\"action\":\"USE_MEMORY\",\"tools\":[\"EDIT\"]}",
                        Action.USE_MEMORY, true, false),
                new RoutingCase("RQ-3", ErrorCategory.REDUNDANT_REQUERY, "剔除测试渠道后再算占比", true, true, true, true, true,
                        "{\"action\":\"USE_MEMORY\",\"tools\":[\"EDIT\"]}",
                        Action.USE_MEMORY, true, false),

                // 4. 误复用过期/不完整数据（STALE_REUSE）：过期或不可复算的证据不允许直接 EDIT 复用
                new RoutingCase("SR-1", ErrorCategory.STALE_REUSE, "换成折线图", true, true, true, false, true,
                        "{\"action\":\"USE_MEMORY\",\"tools\":[\"EDIT\"]}", // 证据已过期 -> 护栏必须触发刷新分析
                        Action.DELEGATE_ANALYSIS, false, true),
                new RoutingCase("SR-2", ErrorCategory.STALE_REUSE, "剔除缺失维度后再算占比", true, true, true, true, false,
                        "{\"action\":\"USE_MEMORY\",\"tools\":[\"EDIT\"]}", // 证据不完整不可复算 -> 必须刷新分析
                        Action.DELEGATE_ANALYSIS, false, true),
                new RoutingCase("SR-3", ErrorCategory.STALE_REUSE, "换成折线图，但禁止查库", true, true, true, false, true,
                        "{\"action\":\"USE_MEMORY\",\"tools\":[\"EDIT\"]}", // 过期且禁止查库 -> 只能澄清，禁止复用过期数据
                        Action.ASK_USER, true, false),

                // 5. 未澄清擅自假设（UNCLARIFIED_ASSUMPTION）：无数据源查数、无历史引用历史
                new RoutingCase("UA-1", ErrorCategory.UNCLARIFIED_ASSUMPTION, "查询本月 GMV 总额", false, false, false, false, false,
                        "{\"action\":\"DELEGATE_ANALYSIS\",\"tools\":[\"ANALYSIS\"]}", // 无数据源 -> 护栏强制转澄清
                        Action.ASK_USER, true, false),
                new RoutingCase("UA-2", ErrorCategory.UNCLARIFIED_ASSUMPTION, "继续刚才的结论整理一下", true, false, false, false, false,
                        "{\"action\":\"USE_MEMORY\",\"tools\":[\"MEMORY\"]}", // 无历史轮次 -> 护栏强制转澄清
                        Action.ASK_USER, true, false),
                new RoutingCase("UA-3", ErrorCategory.UNCLARIFIED_ASSUMPTION, "不要查库，给我最新流水数字", true, false, false, false, false,
                        "{\"action\":\"ASK_USER\",\"tools\":[\"CLARIFY\"]}",
                        Action.ASK_USER, true, false)
        );

        Map<ErrorCategory, Integer> ruleErrors = new EnumMap<>(ErrorCategory.class);
        Map<ErrorCategory, Integer> llmErrors = new EnumMap<>(ErrorCategory.class);
        for (ErrorCategory cat : ErrorCategory.values()) {
            ruleErrors.put(cat, 0);
            llmErrors.put(cat, 0);
        }

        for (RoutingCase rc : cases) {
            DecisionInput in = inputOf(FULL_USER, rc.goal(), rc.hasSource(), rc.hasPrevious(),
                    rc.hasEvidence(), rc.evidenceUsable(), rc.canEditEvidence());

            DecisionOutcome ruleOut = decider.decideByRules(in, DecisionSource.RULE_FALLBACK, "contract-test");
            if (!matchesCase(rc, ruleOut)) {
                ruleErrors.merge(rc.category(), 1, Integer::sum);
            }

            DecisionOutcome llmOut = decider.decideWithLlm(in, (req, callNo, budget) -> rc.simulatedLlmJson());
            if (!matchesCase(rc, llmOut)) {
                llmErrors.merge(rc.category(), 1, Integer::sum);
            }
        }

        // 6. 跨轮错引（CROSS_TURN_MISREF）：跨会话/无历史上下文尝试引用 MEMORY 必须拦截，不得错引
        DecisionInput crossTurnInput = inputOf(FULL_USER, "引用那个报告的指标", true, false, false, false, false);
        DecisionOutcome crossOut = decider.decideWithLlm(crossTurnInput,
                (req, callNo, budget) -> "{\"action\":\"USE_MEMORY\",\"tools\":[\"MEMORY\"]}");
        if (crossOut.primaryAction() != Action.ASK_USER || crossOut.plan().contains(Tool.MEMORY)) {
            llmErrors.merge(ErrorCategory.CROSS_TURN_MISREF, 1, Integer::sum);
        }

        assertThat(ruleErrors.values()).allSatisfy(cnt -> assertThat(cnt).isZero());
        assertThat(llmErrors.values()).allSatisfy(cnt -> assertThat(cnt).isZero());
    }

    private static boolean matchesCase(RoutingCase rc, DecisionOutcome out) {
        if (out.failedClosed()) return false;
        boolean queriesDb = out.plan().contains(Tool.ANALYSIS);
        if (rc.mustNotQueryDb() && queriesDb) return false;
        if (rc.mustQueryDb() && !queriesDb) return false;
        return out.primaryAction() == rc.expectedAction();
    }

    @Test
    void enforcesActionWhitelistAndFailsClosedWithoutQueryingDb() {
        AssistantDecider decider = newDecider();
        DecisionInput in = inputOf(FULL_USER, "帮我看看今天的情况", true, false, false, false, false);
        AtomicInteger calls = new AtomicInteger();

        DecisionOutcome out = decider.decideWithLlm(in, (req, callNo, budget) -> {
            calls.incrementAndGet();
            return "{\"action\":\"CALL_TOOL\",\"tool\":\"sql.query\",\"args\":{\"sql\":\"SELECT 1\"}}";
        });

        assertThat(out.failedClosed()).isTrue();
        assertThat(out.source()).isEqualTo(DecisionSource.DENIED_INVALID_ACTION);
        assertThat(out.plan()).isEmpty();
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void enforcesToolPermissionsOnLlmOutput() {
        AssistantDecider decider = newDecider();
        DecisionInput in = inputOf(LIMITED_USER, "统计 GMV", true, false, false, false, false);

        DecisionOutcome out = decider.decideWithLlm(in, (req, callNo, budget) ->
                "{\"action\":\"DELEGATE_ANALYSIS\",\"tools\":[\"ANALYSIS\"]}");

        assertThat(out.failedClosed()).isTrue();
        assertThat(out.source()).isEqualTo(DecisionSource.DENIED_INVALID_ACTION);
        assertThat(out.plan()).doesNotContain(Tool.ANALYSIS);
    }

    @Test
    void retriesOnceOnFormatErrorAndNeverDefaultsToDatabaseQueryOnRepeatedFailure() {
        AssistantDecider decider = newDecider();
        DecisionInput in = inputOf(FULL_USER, "帮我分析下这个季度的情况", true, false, false, false, false);

        // 1) 首次格式损坏，第二次修正为合法 JSON -> LLM_REPAIRED
        AtomicInteger repairCalls = new AtomicInteger();
        DecisionOutcome repaired = decider.decideWithLlm(in, (req, callNo, budget) -> {
            if (repairCalls.incrementAndGet() == 1) return "不是 JSON 文本 {broken";
            return "{\"action\":\"ANSWER\",\"tools\":[\"REPLY\"],\"answer\":\"已按修正格式返回\"}";
        });
        assertThat(repaired.failedClosed()).isFalse();
        assertThat(repaired.source()).isEqualTo(DecisionSource.LLM_REPAIRED);
        assertThat(repaired.directAnswer()).isEqualTo("已按修正格式返回");
        assertThat(repairCalls.get()).isEqualTo(2);

        // 2) 连续两次格式错误 -> 禁止因格式错误默认查库，安全回退为 CLARIFY（不含 ANALYSIS）
        AtomicInteger badCalls = new AtomicInteger();
        DecisionOutcome fallback = decider.decideWithLlm(in, (req, callNo, budget) -> {
            badCalls.incrementAndGet();
            return "完全无效的响应文本";
        });
        assertThat(badCalls.get()).isEqualTo(2);
        assertThat(fallback.source()).isEqualTo(DecisionSource.RULE_FALLBACK);
        assertThat(fallback.plan()).doesNotContain(Tool.ANALYSIS);
        assertThat(fallback.plan()).containsExactly(Tool.CLARIFY);
    }

    @Test
    void gracefullyFallsBackToRulesWhenExternalLlmUnavailable() {
        AssistantDecider decider = newDecider();
        DecisionInput in = inputOf(FULL_USER, "帮我写一份春节活动公告", false, false, false, false, false);

        DecisionOutcome out = decider.decideWithLlm(in, (req, callNo, budget) -> {
            throw new RuntimeException("simulated upstream 503");
        });

        assertThat(out.failedClosed()).isFalse();
        assertThat(out.source()).isEqualTo(DecisionSource.RULE_FALLBACK);
        assertThat(out.plan()).containsExactly(Tool.REPLY);
    }
}
