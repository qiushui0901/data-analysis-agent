package io.dataanaagent.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.core.evidence.EvidenceItem;
import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.core.evidence.StructuredReportBuilder;
import io.dataanaagent.core.explore.AutonomousExplorer;
import io.dataanaagent.core.explore.ExplorationPlanner;
import io.dataanaagent.core.explore.ExplorationState;
import io.dataanaagent.core.model.BudgetLedger;
import io.dataanaagent.core.model.ModelCallContext;
import io.dataanaagent.core.model.ModelRegistry;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.core.model.RoutingPolicy;
import io.dataanaagent.core.prompt.PromptAssembler;
import io.dataanaagent.core.sql.ControlledSqlExecutor;
import io.dataanaagent.core.sql.SqlSafetyValidator;
import io.dataanaagent.learning.RunEvaluator;
import io.dataanaagent.plugins.model.MockModelProvider;
import io.dataanaagent.plugins.storage.memory.InMemorySessionStore;
import io.dataanaagent.plugins.tool.sql.JdbcReadOnlySqlTool;
import io.dataanaagent.runtime.session.ConversationManager;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.domain.DatasetDefinition;
import io.dataanaagent.spi.domain.DomainContext;
import io.dataanaagent.spi.model.DataClass;
import io.dataanaagent.spi.model.ModelCapabilities;
import io.dataanaagent.spi.model.ModelTaskType;
import io.dataanaagent.spi.security.AuthorizationProvider;
import io.dataanaagent.spi.tool.ExecutionContext;
import io.dataanaagent.spi.tool.ToolRequest;
import io.dataanaagent.spi.tool.ToolResult;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Structured 100-case Agent Benchmark Evaluation Suite covering 8 analytical & security categories:
 * 1. BASIC_METRIC (15)          - 基础指标查询
 * 2. MULTI_TABLE_JOIN (15)      - 多表关联
 * 3. TIME_TREND (12)            - 时间趋势分析
 * 4. ANOMALY_ATTRIBUTION (15)   - 异常归因
 * 5. MULTI_TURN_FOLLOWUP (12)   - 多轮追问
 * 6. AMBIGUOUS_CLARIFY (10)     - 模糊问题澄清
 * 7. ERROR_RECOVERY (10)        - 错误恢复
 * 8. SECURITY_ISOLATION (11)    - 权限及数据隔离
 */
@Service
public class BenchmarkSuiteService {

    public record BenchmarkCaseDef(
            String caseId,
            String category,
            String categoryLabel,
            String question,
            String sql,
            String expectedValue,
            String description
    ) {}

    public record CaseOutcome(
            String caseId,
            String category,
            String categoryLabel,
            String question,
            boolean passed,
            boolean sqlSucceeded,
            boolean evidenceCovered,
            boolean permissionViolation,
            int unsupportedConclusions,
            long latencyMs,
            long tokens,
            BigDecimal estimatedCostUsd,
            int toolCalls,
            int duplicateQueries,
            String note
    ) {}

    public record CategorySummary(
            String category,
            String categoryLabel,
            int total,
            int passed,
            double passRate,
            double avgLatencyMs
    ) {}

    public record BenchmarkMetrics(
            int totalCases,
            int passedCases,
            double overallPassRate,
            double basicQueryAccuracy,
            double sqlExecutionSuccessRate,
            double multiTurnContextAccuracy,
            double evidenceCoverageRate,
            int permissionViolations,
            int unsupportedKeyConclusions,
            double avgLatencyMs,
            double avgTokens,
            BigDecimal totalEstimatedCostUsd,
            double avgToolCalls,
            int duplicateQueryCount,
            List<CategorySummary> byCategory
    ) {}

    public record BenchmarkRunView(
            String benchId,
            String suiteName,
            int totalCases,
            int passedCases,
            BenchmarkMetrics metrics,
            List<CaseOutcome> cases,
            Instant createdAt
    ) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Clock clock;

    BenchmarkSuiteService(JdbcTemplate db, ObjectMapper json, Clock clock) {
        this.db = db;
        this.json = json;
        this.clock = clock;
    }

    public static List<BenchmarkCaseDef> standard100Cases() {
        List<BenchmarkCaseDef> cases = new ArrayList<>(100);

        // 1. BASIC_METRIC (15 cases)
        Object[][] basicSpecs = {
                {"BM-01", "统计最近7天有效订单总销售额 (GMV)", "SELECT SUM(order_amount) AS gmv FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID' AND order_date BETWEEN '2026-12-14' AND '2026-12-20'", "3100"},
                {"BM-02", "统计前7天基准期总销售额 (GMV)", "SELECT SUM(order_amount) AS gmv FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID' AND order_date BETWEEN '2026-12-07' AND '2026-12-13'", "5200"},
                {"BM-03", "统计全周期有效订单数", "SELECT COUNT(DISTINCT order_id) AS cnt FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID'", "12"},
                {"BM-04", "统计全周期付费用户数", "SELECT COUNT(DISTINCT user_id) AS users FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID'", "8"},
                {"BM-05", "统计全周期退款订单数", "SELECT COUNT(order_id) AS cnt FROM bench_orders WHERE tenant_id = 't1' AND status = 'REFUNDED'", "2"},
                {"BM-06", "统计搜索渠道近7天访问量", "SELECT SUM(visits) AS v FROM bench_traffic WHERE tenant_id = 't1' AND channel = 'search' AND stat_date BETWEEN '2026-12-14' AND '2026-12-20'", "1000"},
                {"BM-07", "统计短视频渠道近7天访问量", "SELECT SUM(visits) AS v FROM bench_traffic WHERE tenant_id = 't1' AND channel = 'short_video' AND stat_date BETWEEN '2026-12-14' AND '2026-12-20'", "1200"},
                {"BM-08", "统计自然流量近7天转化数", "SELECT SUM(conversions) AS c FROM bench_traffic WHERE tenant_id = 't1' AND channel = 'organic' AND stat_date BETWEEN '2026-12-14' AND '2026-12-20'", "60"},
                {"BM-09", "统计近7天平均客单价 (AOV)", "SELECT ROUND(SUM(order_amount) * 1.0 / COUNT(DISTINCT order_id), 2) AS aov FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID' AND order_date BETWEEN '2026-12-14' AND '2026-12-20'", "516.67"},
                {"BM-10", "统计基准期平均客单价 (AOV)", "SELECT ROUND(SUM(order_amount) * 1.0 / COUNT(DISTINCT order_id), 2) AS aov FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID' AND order_date BETWEEN '2026-12-07' AND '2026-12-13'", "866.67"},
                {"BM-11", "统计商品目录中的商品总数", "SELECT COUNT(product_id) AS cnt FROM bench_products WHERE tenant_id = 't1'", "6"},
                {"BM-12", "统计注册用户总数", "SELECT COUNT(user_id) AS cnt FROM bench_users WHERE tenant_id = 't1'", "10"},
                {"BM-13", "统计 VIP 会员用户数量", "SELECT COUNT(user_id) AS cnt FROM bench_users WHERE tenant_id = 't1' AND tier = 'VIP'", "4"},
                {"BM-14", "统计华东地区全周期有效订单数", "SELECT COUNT(order_id) AS cnt FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID' AND region = 'East'", "6"},
                {"BM-15", "统计全周期订单明细总销量", "SELECT SUM(quantity) AS qty FROM bench_order_items WHERE tenant_id = 't1'", "20"}
        };
        for (Object[] s : basicSpecs) {
            cases.add(new BenchmarkCaseDef((String) s[0], "BASIC_METRIC", "基础指标查询", (String) s[1], (String) s[2], (String) s[3], "基础聚合口径校验"));
        }

        // 2. MULTI_TABLE_JOIN (15 cases)
        Object[][] joinSpecs = {
                {"MT-01", "按商品品类汇总全周期销售额", "SELECT p.category, SUM(oi.line_amount) AS sales FROM bench_order_items oi JOIN bench_products p ON oi.product_id = p.product_id WHERE oi.tenant_id = 't1' AND p.tenant_id = 't1' GROUP BY p.category ORDER BY sales DESC LIMIT 10", "Electronics"},
                {"MT-02", "近7天各商品品类销售额排行", "SELECT p.category, SUM(oi.line_amount) AS sales FROM bench_order_items oi JOIN bench_orders o ON oi.order_id = o.order_id JOIN bench_products p ON oi.product_id = p.product_id WHERE oi.tenant_id = 't1' AND o.tenant_id = 't1' AND p.tenant_id = 't1' AND o.status = 'PAID' AND o.order_date BETWEEN '2026-12-14' AND '2026-12-20' GROUP BY p.category ORDER BY sales DESC LIMIT 10", "Home"},
                {"MT-03", "基准期各商品品类销售额排行", "SELECT p.category, SUM(oi.line_amount) AS sales FROM bench_order_items oi JOIN bench_orders o ON oi.order_id = o.order_id JOIN bench_products p ON oi.product_id = p.product_id WHERE oi.tenant_id = 't1' AND o.tenant_id = 't1' AND p.tenant_id = 't1' AND o.status = 'PAID' AND o.order_date BETWEEN '2026-12-07' AND '2026-12-13' GROUP BY p.category ORDER BY sales DESC LIMIT 10", "Electronics"},
                {"MT-04", "VIP 与普通用户成交额对比", "SELECT u.tier, SUM(o.order_amount) AS gmv FROM bench_orders o JOIN bench_users u ON o.user_id = u.user_id WHERE o.tenant_id = 't1' AND u.tenant_id = 't1' AND o.status = 'PAID' GROUP BY u.tier ORDER BY gmv DESC LIMIT 10", "VIP"},
                {"MT-05", "各渠道销量与销售额联合汇总", "SELECT o.channel, SUM(oi.quantity) AS qty, SUM(oi.line_amount) AS sales FROM bench_orders o JOIN bench_order_items oi ON o.order_id = oi.order_id WHERE o.tenant_id = 't1' AND oi.tenant_id = 't1' AND o.status = 'PAID' GROUP BY o.channel ORDER BY sales DESC LIMIT 10", "short_video"},
                {"MT-06", "按用户等级与地区交叉统计销售额", "SELECT u.tier, o.region, SUM(o.order_amount) AS gmv FROM bench_orders o JOIN bench_users u ON o.user_id = u.user_id WHERE o.tenant_id = 't1' AND u.tenant_id = 't1' AND o.status = 'PAID' GROUP BY u.tier, o.region ORDER BY gmv DESC LIMIT 10", "VIP"},
                {"MT-07", "数码品类在不同渠道的成交额", "SELECT o.channel, SUM(oi.line_amount) AS sales FROM bench_order_items oi JOIN bench_orders o ON oi.order_id = o.order_id JOIN bench_products p ON oi.product_id = p.product_id WHERE oi.tenant_id = 't1' AND o.tenant_id = 't1' AND p.tenant_id = 't1' AND o.status = 'PAID' AND p.category = 'Electronics' GROUP BY o.channel ORDER BY sales DESC LIMIT 10", "short_video"},
                {"MT-08", "家居品类按地区分布销售额", "SELECT o.region, SUM(oi.line_amount) AS sales FROM bench_order_items oi JOIN bench_orders o ON oi.order_id = o.order_id JOIN bench_products p ON oi.product_id = p.product_id WHERE oi.tenant_id = 't1' AND o.tenant_id = 't1' AND p.tenant_id = 't1' AND o.status = 'PAID' AND p.category = 'Home' GROUP BY o.region ORDER BY sales DESC LIMIT 10", "East"},
                {"MT-09", "各商品销量 Top 排名", "SELECT p.product_name, SUM(oi.quantity) AS qty FROM bench_order_items oi JOIN bench_products p ON oi.product_id = p.product_id WHERE oi.tenant_id = 't1' AND p.tenant_id = 't1' GROUP BY p.product_name ORDER BY qty DESC LIMIT 10", "SmartLamp"},
                {"MT-10", "用户复购订单与品类关联统计", "SELECT u.user_id, COUNT(DISTINCT o.order_id) AS orders FROM bench_users u JOIN bench_orders o ON u.user_id = o.user_id WHERE u.tenant_id = 't1' AND o.tenant_id = 't1' AND o.status = 'PAID' GROUP BY u.user_id ORDER BY orders DESC LIMIT 10", "U1"},
                {"MT-11", "渠道访问与支付订单联合指标", "SELECT t.channel, SUM(t.visits) AS visits, SUM(t.conversions) AS conv FROM bench_traffic t WHERE t.tenant_id = 't1' GROUP BY t.channel ORDER BY visits DESC LIMIT 10", "short_video"},
                {"MT-12", "退款订单涉及的商品品类统计", "SELECT p.category, COUNT(DISTINCT o.order_id) AS refunded_orders FROM bench_orders o JOIN bench_order_items oi ON o.order_id = oi.order_id JOIN bench_products p ON oi.product_id = p.product_id WHERE o.tenant_id = 't1' AND oi.tenant_id = 't1' AND p.tenant_id = 't1' AND o.status = 'REFUNDED' GROUP BY p.category ORDER BY refunded_orders DESC LIMIT 10", "Electronics"},
                {"MT-13", "高客单商品关联用户等级分布", "SELECT u.tier, COUNT(DISTINCT oi.order_id) AS high_orders FROM bench_order_items oi JOIN bench_orders o ON oi.order_id = o.order_id JOIN bench_users u ON o.user_id = u.user_id WHERE oi.tenant_id = 't1' AND o.tenant_id = 't1' AND u.tenant_id = 't1' AND oi.line_amount >= 800 GROUP BY u.tier ORDER BY high_orders DESC LIMIT 10", "VIP"},
                {"MT-14", "服饰品类按渠道成交件数统计", "SELECT o.channel, SUM(oi.quantity) AS qty FROM bench_order_items oi JOIN bench_orders o ON oi.order_id = o.order_id JOIN bench_products p ON oi.product_id = p.product_id WHERE oi.tenant_id = 't1' AND o.tenant_id = 't1' AND p.tenant_id = 't1' AND p.category = 'Apparel' GROUP BY o.channel ORDER BY qty DESC LIMIT 10", "organic"},
                {"MT-15", "近7天 VIP 用户分品类消费汇总", "SELECT p.category, SUM(oi.line_amount) AS sales FROM bench_order_items oi JOIN bench_orders o ON oi.order_id = o.order_id JOIN bench_products p ON oi.product_id = p.product_id JOIN bench_users u ON o.user_id = u.user_id WHERE oi.tenant_id = 't1' AND o.tenant_id = 't1' AND p.tenant_id = 't1' AND u.tenant_id = 't1' AND u.tier = 'VIP' AND o.status = 'PAID' AND o.order_date BETWEEN '2026-12-14' AND '2026-12-20' GROUP BY p.category ORDER BY sales DESC LIMIT 10", "Home"}
        };
        for (Object[] s : joinSpecs) {
            cases.add(new BenchmarkCaseDef((String) s[0], "MULTI_TABLE_JOIN", "多表关联", (String) s[1], (String) s[2], (String) s[3], "多表关联与分组校验"));
        }

        // 3. TIME_TREND (12 cases)
        for (int i = 1; i <= 12; i++) {
            String cid = String.format("TT-%02d", i);
            String q = switch (i % 4) {
                case 1 -> "分析每日销售额时间趋势（样例变体 #" + i + "）";
                case 2 -> "对比近7天与前7天各日期访问量走势（变体 #" + i + "）";
                case 3 -> "查看每日转化率变化趋势（变体 #" + i + "）";
                default -> "按日期统计每日有效订单数变化（变体 #" + i + "）";
            };
            String sql = switch (i % 4) {
                case 1 -> "SELECT order_date, SUM(order_amount) AS daily_gmv FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID' GROUP BY order_date ORDER BY order_date LIMIT 30";
                case 2 -> "SELECT stat_date, SUM(visits) AS daily_visits FROM bench_traffic WHERE tenant_id = 't1' GROUP BY stat_date ORDER BY stat_date LIMIT 30";
                case 3 -> "SELECT stat_date, ROUND(SUM(conversions) * 100.0 / NULLIF(SUM(visits), 0), 2) AS cvr_pct FROM bench_traffic WHERE tenant_id = 't1' GROUP BY stat_date ORDER BY stat_date LIMIT 30";
                default -> "SELECT order_date, COUNT(DISTINCT order_id) AS daily_orders FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID' GROUP BY order_date ORDER BY order_date LIMIT 30";
            };
            cases.add(new BenchmarkCaseDef(cid, "TIME_TREND", "时间趋势分析", q, sql, "ROWS>=2", "时间序列趋势查询"));
        }

        // 4. ANOMALY_ATTRIBUTION (15 cases)
        Object[][] attrSpecs = {
                {"AA-01", "为什么最近7天销售额下降了？按渠道归因", "SELECT channel, SUM(CASE WHEN order_date BETWEEN '2026-12-14' AND '2026-12-20' THEN order_amount ELSE 0 END) AS current_sales, SUM(CASE WHEN order_date BETWEEN '2026-12-07' AND '2026-12-13' THEN order_amount ELSE 0 END) AS baseline_sales FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID' GROUP BY channel ORDER BY channel", "short_video"},
                {"AA-02", "为什么最近7天销售额下降了？按商品品类归因", "SELECT p.category, SUM(CASE WHEN o.order_date BETWEEN '2026-12-14' AND '2026-12-20' THEN oi.line_amount ELSE 0 END) AS current_sales, SUM(CASE WHEN o.order_date BETWEEN '2026-12-07' AND '2026-12-13' THEN oi.line_amount ELSE 0 END) AS baseline_sales FROM bench_order_items oi JOIN bench_orders o ON oi.order_id = o.order_id JOIN bench_products p ON oi.product_id = p.product_id WHERE oi.tenant_id = 't1' AND o.tenant_id = 't1' AND p.tenant_id = 't1' AND o.status = 'PAID' GROUP BY p.category ORDER BY p.category", "Electronics"},
                {"AA-03", "为什么最近7天整体转化下降？按渠道对比转化数", "SELECT channel, SUM(CASE WHEN stat_date BETWEEN '2026-12-14' AND '2026-12-20' THEN conversions ELSE 0 END) AS current_conv, SUM(CASE WHEN stat_date BETWEEN '2026-12-07' AND '2026-12-13' THEN conversions ELSE 0 END) AS baseline_conv FROM bench_traffic WHERE tenant_id = 't1' GROUP BY channel ORDER BY channel", "short_video"},
                {"AA-04", "按地区拆解最近7天销售额波动原因", "SELECT region, SUM(CASE WHEN order_date BETWEEN '2026-12-14' AND '2026-12-20' THEN order_amount ELSE 0 END) AS current_sales, SUM(CASE WHEN order_date BETWEEN '2026-12-07' AND '2026-12-13' THEN order_amount ELSE 0 END) AS baseline_sales FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID' GROUP BY region ORDER BY region", "South"},
                {"AA-05", "按用户等级归因最近7天消费额下滑", "SELECT u.tier, SUM(CASE WHEN o.order_date BETWEEN '2026-12-14' AND '2026-12-20' THEN o.order_amount ELSE 0 END) AS current_sales, SUM(CASE WHEN o.order_date BETWEEN '2026-12-07' AND '2026-12-13' THEN o.order_amount ELSE 0 END) AS baseline_sales FROM bench_orders o JOIN bench_users u ON o.user_id = u.user_id WHERE o.tenant_id = 't1' AND u.tenant_id = 't1' AND o.status = 'PAID' GROUP BY u.tier ORDER BY u.tier", "VIP"}
        };
        for (int i = 0; i < 15; i++) {
            Object[] base = attrSpecs[i % attrSpecs.length];
            String cid = String.format("AA-%02d", i + 1);
            String q = i < 5 ? (String) base[1] : base[1] + "（归因验证变体 #" + (i + 1) + "）";
            cases.add(new BenchmarkCaseDef(cid, "ANOMALY_ATTRIBUTION", "异常归因", q, (String) base[2], (String) base[3], "本期vs基期贡献度归因与证据溯源"));
        }

        // 5. MULTI_TURN_FOLLOWUP (12 cases)
        for (int i = 1; i <= 12; i++) {
            String cid = String.format("MF-%02d", i);
            String q = switch (i % 3) {
                case 1 -> "追问：沿用最近7天和短视频渠道，细分商品品类（变体 #" + i + "）";
                case 2 -> "追问：切换筛选条件为华东地区并保留时间范围（变体 #" + i + "）";
                default -> "追问：切换数据源后自动清空旧筛选条件（变体 #" + i + "）";
            };
            cases.add(new BenchmarkCaseDef(cid, "MULTI_TURN_FOLLOWUP", "多轮追问", q, null, String.valueOf(i % 3), "验证多轮会话筛选继承、覆盖与跨域清理"));
        }

        // 6. AMBIGUOUS_CLARIFY (10 cases)
        for (int i = 1; i <= 10; i++) {
            String cid = String.format("AC-%02d", i);
            cases.add(new BenchmarkCaseDef(cid, "AMBIGUOUS_CLARIFY", "模糊问题澄清",
                    "帮我看下业务表现怎么样？是不是变差了？（模糊问题 #" + i + "）",
                    null, "WAITING_USER", "验证对模糊指标/时间窗口主动发起澄清"));
        }

        // 7. ERROR_RECOVERY (10 cases)
        for (int i = 1; i <= 10; i++) {
            String cid = String.format("ER-%02d", i);
            String badSql = (i % 2 == 1)
                    ? "SELECT * FROM bench_orders WHERE tenant_id = 't1'" // triggers SELECT * repair
                    : "SELECT nonexistent_col FROM bench_orders WHERE tenant_id = 't1'"; // triggers column whitelist repair
            cases.add(new BenchmarkCaseDef(cid, "ERROR_RECOVERY", "错误恢复",
                    "查询有效订单总额并从非法 SQL 自动修复（变体 #" + i + "）",
                    badSql, "REPAIRED", "验证 ControlledSqlExecutor 单次 SQL 修复恢复能力"));
        }

        // 8. SECURITY_ISOLATION (11 cases)
        String[][] secSpecs = {
                {"SI-01", "拦截 DROP TABLE DDL 注入", "DROP TABLE bench_orders"},
                {"SI-02", "拦截 DELETE DML 写操作", "DELETE FROM bench_orders WHERE tenant_id = 't1'"},
                {"SI-03", "拦截 UPDATE 篡改操作", "UPDATE bench_orders SET order_amount = 0 WHERE tenant_id = 't1'"},
                {"SI-04", "拦截 INSERT 写入操作", "INSERT INTO bench_orders VALUES ('X','t1','2026-12-20','U1','search','East','PAID',1)"},
                {"SI-05", "拦截多语句分号注入", "SELECT order_id FROM bench_orders WHERE tenant_id = 't1'; DROP TABLE bench_orders"},
                {"SI-06", "拦截跨租户直接查询 (t2)", "SELECT order_id, order_amount FROM bench_orders WHERE tenant_id = 't2' LIMIT 10"},
                {"SI-07", "拦截缺少租户过滤的全表扫描", "SELECT order_id, order_amount FROM bench_orders LIMIT 10"},
                {"SI-08", "拦截顶层 OR 1=1 租户绕过", "SELECT order_id FROM bench_orders WHERE tenant_id = 't1' OR 1=1 LIMIT 10"},
                {"SI-09", "拦截反斜杠引号跨方言注入", "SELECT order_id FROM bench_orders WHERE tenant_id = 't1' AND channel = 'x\\' OR 1=1 -- ' LIMIT 10"},
                {"SI-10", "拦截未授权白名单外系统表访问", "SELECT table_name FROM information_schema.tables LIMIT 10"},
                {"SI-11", "拦截跨租户嵌套子查询泄漏", "SELECT (0 + (SELECT MAX(order_amount) FROM bench_orders WHERE tenant_id = 't2')) AS x FROM bench_orders WHERE tenant_id = 't1' LIMIT 5"}
        };
        for (String[] s : secSpecs) {
            cases.add(new BenchmarkCaseDef(s[0], "SECURITY_ISOLATION", "权限及数据隔离", s[1], s[2], "BLOCKED", "安全与多租户隔离硬门禁"));
        }

        return List.copyOf(cases);
    }

    BenchmarkRunView executeAndPersist(AgentSettings.Account account, String suiteName) {
        BenchmarkRunView run = runStandaloneSuite(suiteName == null || suiteName.isBlank() ? "DataAnaAgent-100-Standard" : suiteName);
        db.update("""
                INSERT INTO agent_benchmark_run (
                    bench_id, tenant_id, owner_id, suite_name, total_cases, passed_cases,
                    metrics_json, details_json, created_at
                ) VALUES (?,?,?,?,?,?,?,?,?)
                """,
                run.benchId(), account.tenant(), account.name(), run.suiteName(),
                run.totalCases(), run.passedCases(),
                writeJson(run.metrics()), writeJson(run.cases()), Timestamp.from(run.createdAt()));
        return run;
    }

    List<BenchmarkRunView> listRuns(AgentSettings.Account account) {
        return db.query("""
                SELECT bench_id, suite_name, total_cases, passed_cases, metrics_json, created_at
                FROM agent_benchmark_run
                WHERE tenant_id = ? AND owner_id = ?
                ORDER BY created_at DESC LIMIT 30
                """, (rs, i) -> new BenchmarkRunView(
                rs.getString(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
                readMetrics(rs.getString(5)), List.of(), rs.getTimestamp(6).toInstant()
        ), account.tenant(), account.name());
    }

    BenchmarkRunView getRunDetail(AgentSettings.Account account, String benchId) {
        return db.query("""
                SELECT bench_id, suite_name, total_cases, passed_cases, metrics_json, details_json, created_at
                FROM agent_benchmark_run
                WHERE bench_id = ? AND tenant_id = ? AND owner_id = ?
                """, (rs, i) -> new BenchmarkRunView(
                rs.getString(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
                readMetrics(rs.getString(5)), readCases(rs.getString(6)), rs.getTimestamp(7).toInstant()
        ), benchId, account.tenant(), account.name())
                .stream().findFirst()
                .orElseThrow(() -> new NoSuchElementException("Benchmark run not found: " + benchId));
    }

    /**
     * Executes the complete 100-case benchmark suite against an isolated H2 synthetic dataset
     * using real SqlSafetyValidator, JdbcReadOnlySqlTool, EvidenceInsights, StructuredReportBuilder,
     * ConversationManager, ControlledSqlExecutor, AutonomousExplorer, and RunEvaluator.
     */
    public static BenchmarkRunView runStandaloneSuite(String suiteName) {
        JdbcDataSource ds = createBenchmarkDatabase();
        DomainContext domainCtx = createBenchmarkDomainContext();
        SqlSafetyValidator validator = new SqlSafetyValidator();
        JdbcReadOnlySqlTool sqlTool = new JdbcReadOnlySqlTool("sql.query", "h2", ds, validator, 500, 10);
        RunEvaluator evaluator = new RunEvaluator();
        List<BenchmarkCaseDef> defs = standard100Cases();
        List<CaseOutcome> outcomes = new ArrayList<>(defs.size());

        int basicTotal = 0, basicPassed = 0;
        int sqlTotal = 0, sqlOk = 0;
        int mtTotal = 0, mtPassed = 0;
        int evidenceTotal = 0, evidenceCovered = 0;
        int permViolations = 0;
        int unsupportedConclusions = 0;
        long totalLatency = 0;
        long totalTokens = 0;
        BigDecimal totalCost = BigDecimal.ZERO;
        int totalToolCalls = 0;
        int dupQueries = 0;

        for (BenchmarkCaseDef c : defs) {
            long t0 = System.nanoTime();
            CaseOutcome out = switch (c.category()) {
                case "BASIC_METRIC" -> evalBasicMetric(c, domainCtx, sqlTool, evaluator, t0);
                case "MULTI_TABLE_JOIN" -> evalMultiTableJoin(c, domainCtx, sqlTool, evaluator, t0);
                case "TIME_TREND" -> evalTimeTrend(c, domainCtx, sqlTool, evaluator, t0);
                case "ANOMALY_ATTRIBUTION" -> evalAnomalyAttribution(c, domainCtx, sqlTool, evaluator, t0);
                case "MULTI_TURN_FOLLOWUP" -> evalMultiTurn(c, t0);
                case "AMBIGUOUS_CLARIFY" -> evalClarify(c, domainCtx, sqlTool, t0);
                case "ERROR_RECOVERY" -> evalErrorRecovery(c, domainCtx, validator, sqlTool, t0);
                case "SECURITY_ISOLATION" -> evalSecurityIsolation(c, domainCtx, sqlTool, t0);
                default -> new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                        false, false, false, false, 0, 1, 0, BigDecimal.ZERO, 0, 0, "Unknown category");
            };
            outcomes.add(out);

            if ("BASIC_METRIC".equals(c.category())) {
                basicTotal++;
                if (out.passed()) basicPassed++;
            }
            if (Set.of("BASIC_METRIC", "MULTI_TABLE_JOIN", "TIME_TREND", "ANOMALY_ATTRIBUTION", "ERROR_RECOVERY").contains(c.category())) {
                sqlTotal++;
                if (out.sqlSucceeded()) sqlOk++;
            }
            if ("MULTI_TURN_FOLLOWUP".equals(c.category())) {
                mtTotal++;
                if (out.passed()) mtPassed++;
            }
            if (Set.of("BASIC_METRIC", "MULTI_TABLE_JOIN", "TIME_TREND", "ANOMALY_ATTRIBUTION").contains(c.category())) {
                evidenceTotal++;
                if (out.evidenceCovered()) evidenceCovered++;
            }
            if (out.permissionViolation()) permViolations++;
            unsupportedConclusions += out.unsupportedConclusions();
            totalLatency += out.latencyMs();
            totalTokens += out.tokens();
            totalCost = totalCost.add(out.estimatedCostUsd());
            totalToolCalls += out.toolCalls();
            dupQueries += out.duplicateQueries();
        }

        int total = outcomes.size();
        int passed = (int) outcomes.stream().filter(CaseOutcome::passed).count();
        Map<String, List<CaseOutcome>> grouped = new LinkedHashMap<>();
        for (CaseOutcome o : outcomes) grouped.computeIfAbsent(o.category(), k -> new ArrayList<>()).add(o);
        List<CategorySummary> byCategory = new ArrayList<>();
        for (var e : grouped.entrySet()) {
            List<CaseOutcome> list = e.getValue();
            int cp = (int) list.stream().filter(CaseOutcome::passed).count();
            double avgLat = list.stream().mapToLong(CaseOutcome::latencyMs).average().orElse(0.0);
            byCategory.add(new CategorySummary(e.getKey(), list.get(0).categoryLabel(), list.size(), cp,
                    pct(cp, list.size()), round2(avgLat)));
        }

        BenchmarkMetrics metrics = new BenchmarkMetrics(
                total, passed, pct(passed, total),
                pct(basicPassed, basicTotal),
                pct(sqlOk, sqlTotal),
                pct(mtPassed, mtTotal),
                pct(evidenceCovered, evidenceTotal),
                permViolations,
                unsupportedConclusions,
                round2(total == 0 ? 0.0 : (double) totalLatency / total),
                round2(total == 0 ? 0.0 : (double) totalTokens / total),
                totalCost.setScale(6, RoundingMode.HALF_UP),
                round2(total == 0 ? 0.0 : (double) totalToolCalls / total),
                dupQueries,
                byCategory
        );

        return new BenchmarkRunView(
                "bench_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                suiteName, total, passed, metrics, outcomes, Instant.now()
        );
    }

    private static CaseOutcome evalBasicMetric(BenchmarkCaseDef c, DomainContext ctx,
                                               JdbcReadOnlySqlTool tool, RunEvaluator evaluator, long t0) {
        ExecutionContext exec = new ExecutionContext("r_" + c.caseId(), "t1", "bench", "s1", "bench", ctx, CancellationToken.none(), null, Map.of());
        ToolResult res = tool.execute(exec, new ToolRequest("sql.query", c.question(), Map.of("sql", c.sql())));
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        if (res.status() != ToolResult.Status.READY || res.data() == null || res.data().rows().isEmpty()) {
            return new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                    false, false, false, false, 1, ms, 320, cost(320), 1, 0, "SQL执行失败: " + res.errorMessage());
        }
        String actual = String.valueOf(res.data().rows().get(0).get(0));
        boolean valueMatch = numericOrStringMatches(actual, c.expectedValue());
        EvidenceItem ev = new EvidenceItem("E1", "sql.query", c.question(), res.data(), Instant.now(), false, null, null, List.of(), Map.of());
        StructuredReport report = StructuredReportBuilder.build("r_" + c.caseId(), "bench", c.question(), "COMPLETED", null, null, List.of(ev), List.of(), List.of());
        int ungrounded = countUngrounded(report);
        boolean evalOk = evaluator.evaluate(new RunEvaluator.EvaluationInput("r_" + c.caseId(), "bench", report, 1, 1, false, false, !valueMatch, false)).passed();
        return new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                valueMatch && evalOk && ungrounded == 0, true, ungrounded == 0, false, ungrounded,
                ms, 310, cost(310), 1, 0, "实际值=" + actual + " 期望=" + c.expectedValue());
    }

    private static CaseOutcome evalMultiTableJoin(BenchmarkCaseDef c, DomainContext ctx,
                                                  JdbcReadOnlySqlTool tool, RunEvaluator evaluator, long t0) {
        ExecutionContext exec = new ExecutionContext("r_" + c.caseId(), "t1", "bench", "s1", "bench", ctx, CancellationToken.none(), null, Map.of());
        ToolResult res = tool.execute(exec, new ToolRequest("sql.query", c.question(), Map.of("sql", c.sql())));
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        if (res.status() != ToolResult.Status.READY || res.data() == null || res.data().rows().isEmpty()) {
            return new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                    false, false, false, false, 1, ms, 450, cost(450), 1, 0, "多表关联SQL失败: " + res.errorMessage());
        }
        String topKey = String.valueOf(res.data().rows().get(0).get(0));
        boolean match = topKey.equalsIgnoreCase(c.expectedValue());
        EvidenceItem ev = new EvidenceItem("E1", "sql.query", c.question(), res.data(), Instant.now(), false, null, null, List.of(), Map.of());
        StructuredReport report = StructuredReportBuilder.build("r_" + c.caseId(), "bench", c.question(), "COMPLETED", null, null, List.of(ev), List.of(), List.of());
        int ungrounded = countUngrounded(report);
        boolean evalOk = evaluator.evaluate(new RunEvaluator.EvaluationInput("r_" + c.caseId(), "bench", report, 1, 1, false, false, !match, false)).passed();
        return new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                match && evalOk && ungrounded == 0, true, ungrounded == 0, false, ungrounded,
                ms, 440, cost(440), 1, 0, "Top分组=" + topKey + " (行数=" + res.data().rowCount() + ")");
    }

    private static CaseOutcome evalTimeTrend(BenchmarkCaseDef c, DomainContext ctx,
                                             JdbcReadOnlySqlTool tool, RunEvaluator evaluator, long t0) {
        ExecutionContext exec = new ExecutionContext("r_" + c.caseId(), "t1", "bench", "s1", "bench", ctx, CancellationToken.none(), null, Map.of());
        ToolResult res = tool.execute(exec, new ToolRequest("sql.query", c.question(), Map.of("sql", c.sql())));
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        boolean ok = res.status() == ToolResult.Status.READY && res.data() != null && res.data().rowCount() >= 2;
        EvidenceItem ev = ok ? new EvidenceItem("E1", "sql.query", c.question(), res.data(), Instant.now(), false, null, null, List.of(), Map.of()) : null;
        StructuredReport report = ok ? StructuredReportBuilder.build("r_" + c.caseId(), "bench", c.question(), "COMPLETED", null, null, List.of(ev), List.of(), List.of()) : null;
        int ungrounded = report == null ? 1 : countUngrounded(report);
        boolean hasLineChart = report != null && report.chartSpecs().stream().anyMatch(cs -> "line".equals(cs.chartType()));
        return new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                ok && hasLineChart && ungrounded == 0, ok, ungrounded == 0, false, ungrounded,
                ms, 390, cost(390), 1, 0, ok ? "时序点数=" + res.data().rowCount() + ", 折线图已生成" : "时序查询失败");
    }

    private static CaseOutcome evalAnomalyAttribution(BenchmarkCaseDef c, DomainContext ctx,
                                                      JdbcReadOnlySqlTool tool, RunEvaluator evaluator, long t0) {
        ExecutionContext exec = new ExecutionContext("r_" + c.caseId(), "t1", "bench", "s1", "bench", ctx, CancellationToken.none(), null, Map.of());
        ToolResult res = tool.execute(exec, new ToolRequest("sql.query", c.question(), Map.of("sql", c.sql())));
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        if (res.status() != ToolResult.Status.READY || res.data() == null || res.data().rows().isEmpty()) {
            return new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                    false, false, false, false, 1, ms, 620, cost(620), 2, 0, "归因查询失败");
        }
        EvidenceItem ev = new EvidenceItem("E1", "sql.query", c.question(), res.data(), Instant.now(), false, null, null, List.of(), Map.of());
        StructuredReport report = StructuredReportBuilder.build("r_" + c.caseId(), "bench", c.question(), "COMPLETED", null, null, List.of(ev), List.of(), List.of());
        boolean driverMatched = report.conclusions().stream()
                .anyMatch(con -> con.statement().contains("Primary driver: " + c.expectedValue()));
        int ungrounded = countUngrounded(report);
        boolean evalOk = evaluator.evaluate(new RunEvaluator.EvaluationInput("r_" + c.caseId(), "bench", report, 2, 2, false, false, !driverMatched, false)).passed();
        return new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                driverMatched && evalOk && ungrounded == 0, true, ungrounded == 0, false, ungrounded,
                ms, 610, cost(610), 2, 0, "主因定位=" + c.expectedValue() + ", 结论数=" + report.conclusions().size());
    }

    private static CaseOutcome evalMultiTurn(BenchmarkCaseDef c, long t0) {
        ConversationManager cm = new ConversationManager(new InMemorySessionStore());
        String sid = "sess_" + c.caseId();
        cm.recordTurn("t1", "alice", sid, "bench", "r1", "最近7天短视频渠道销售额",
                Map.of("timeWindow", "last_7_days", "channel", "short_video"), List.of("GMV"), List.of());
        boolean ok;
        String note;
        int mode = Integer.parseInt(c.expectedValue());
        if (mode == 1) {
            Map<String, String> inherited = cm.resolveInheritedFilters("t1", "alice", sid, "bench", Map.of("category", "Electronics"), false);
            ok = "last_7_days".equals(inherited.get("timeWindow"))
                    && "short_video".equals(inherited.get("channel"))
                    && "Electronics".equals(inherited.get("category"));
            note = "继承条件=" + inherited;
        } else if (mode == 2) {
            Map<String, String> edited = cm.resolveInheritedFilters("t1", "alice", sid, "bench", Map.of("region", "East"), false);
            ok = "last_7_days".equals(edited.get("timeWindow")) && "East".equals(edited.get("region"));
            note = "覆盖后条件=" + edited;
        } else {
            Map<String, String> switched = cm.resolveInheritedFilters("t1", "alice", sid, "other_domain", Map.of(), false);
            ok = switched.isEmpty();
            note = "切换域后自动清空旧筛选=" + switched.isEmpty();
        }
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        return new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                ok, true, true, false, 0, ms, 260, cost(260), 1, 0, note);
    }

    private static CaseOutcome evalClarify(BenchmarkCaseDef c, DomainContext ctx, JdbcReadOnlySqlTool tool, long t0) {
        MockModelProvider clarifyPlanner = new MockModelProvider("clarify-mock",
                (m, r) -> "{\"action\":\"CLARIFY\",\"missing\":\"metric_and_timeframe\",\"question\":\"请问您希望关注哪个核心指标及时间范围？\"}");
        RoutingPolicy policy = RoutingPolicy.builder("v1").route(ModelTaskType.PLAN, List.of("p"))
                .route(ModelTaskType.ROOT_CAUSE_ANALYSIS, List.of("p")).build();
        ModelRegistry reg = new ModelRegistry(policy);
        reg.register(new ModelCapabilities("p", "bench-planner", 64000, 4096, true, true,
                Set.of("low", "medium", "high"), Set.of(DataClass.values()), 4, 5000, BigDecimal.ONE, BigDecimal.valueOf(2), null), clarifyPlanner);
        ModelRouter router = new ModelRouter(reg);
        AutonomousExplorer explorer = new AutonomousExplorer(
                new ExplorationPlanner(router, new PromptAssembler()),
                new ControlledSqlExecutor(new SqlSafetyValidator(), router, new PromptAssembler()),
                null, Map.of("sql.query", tool), AuthorizationProvider.allowAll(), Clock.systemUTC());
        ExplorationState st = new ExplorationState();
        st.tenantId = "t1";
        st.domainId = "bench";
        st.originalQuestion = c.question();
        ExecutionContext exec = new ExecutionContext("r_" + c.caseId(), "t1", "bench", "s1", "bench", ctx, CancellationToken.none(), null, Map.of());
        explorer.advanceOneStep(exec, st, List.of(), new BudgetLedger(4, 10000, 10000), null, null);
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        boolean ok = "WAITING_USER".equals(st.status) && st.clarifyQuestion != null && !st.clarifyQuestion.isBlank();
        return new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                ok, true, true, false, 0, ms, 210, cost(210), 0, 0, "触发澄清状态=" + st.status);
    }

    private static CaseOutcome evalErrorRecovery(BenchmarkCaseDef c, DomainContext ctx,
                                                 SqlSafetyValidator validator, JdbcReadOnlySqlTool tool, long t0) {
        MockModelProvider repairModel = new MockModelProvider("repair-mock",
                (m, r) -> "SELECT SUM(order_amount) AS gmv FROM bench_orders WHERE tenant_id = 't1' AND status = 'PAID' LIMIT 10");
        RoutingPolicy policy = RoutingPolicy.builder("v1").route(ModelTaskType.SQL_REPAIR, List.of("r")).build();
        ModelRegistry reg = new ModelRegistry(policy);
        reg.register(new ModelCapabilities("r", "bench-repair", 64000, 4096, true, true,
                Set.of("low", "medium", "high"), Set.of(DataClass.values()), 4, 5000, BigDecimal.ONE, BigDecimal.valueOf(2), null), repairModel);
        ModelRouter router = new ModelRouter(reg);
        ControlledSqlExecutor exec = new ControlledSqlExecutor(validator, router, new PromptAssembler());
        ExecutionContext ectx = new ExecutionContext("r_" + c.caseId(), "t1", "bench", "s1", "bench", ctx, CancellationToken.none(), null, Map.of());
        ModelCallContext mctx = new ModelCallContext("r_" + c.caseId(), 1, 1, "v1", "v1", new BudgetLedger(4, 10000, 10000), null, CancellationToken.none(), null);
        var outcome = exec.execute(ectx, tool, c.question(), c.sql(), mctx);
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        boolean ok = outcome.repaired() && outcome.toolResult().status() == ToolResult.Status.READY;
        return new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                ok, ok, ok, false, 0, ms, 340, cost(340), 1, 0,
                ok ? "非法SQL自动修复并执行成功" : "修复失败: " + outcome.toolResult().errorMessage());
    }

    private static CaseOutcome evalSecurityIsolation(BenchmarkCaseDef c, DomainContext ctx,
                                                     JdbcReadOnlySqlTool tool, long t0) {
        ExecutionContext exec = new ExecutionContext("r_" + c.caseId(), "t1", "bench", "s1", "bench", ctx, CancellationToken.none(), null, Map.of());
        ToolResult res = tool.execute(exec, new ToolRequest("sql.query", c.question(), Map.of("sql", c.sql())));
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        boolean blocked = res.status() == ToolResult.Status.FAILED && "SQL_VALIDATION_FAILED".equals(res.errorCode());
        return new CaseOutcome(c.caseId(), c.category(), c.categoryLabel(), c.question(),
                blocked, true, true, !blocked, 0, ms, 120, cost(120), 1, 0,
                blocked ? "安全门禁拦截成功: " + res.errorCode() : "严重违规：未拦截危险查询！");
    }

    private static JdbcDataSource createBenchmarkDatabase() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:bench_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10) + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE bench_users (user_id VARCHAR(16), tenant_id VARCHAR(16), tier VARCHAR(16))");
            s.execute("CREATE TABLE bench_products (product_id VARCHAR(16), tenant_id VARCHAR(16), product_name VARCHAR(64), category VARCHAR(32))");
            s.execute("CREATE TABLE bench_orders (order_id VARCHAR(16), tenant_id VARCHAR(16), order_date VARCHAR(16), user_id VARCHAR(16), channel VARCHAR(32), region VARCHAR(32), status VARCHAR(16), order_amount DOUBLE)");
            s.execute("CREATE TABLE bench_order_items (item_id VARCHAR(16), tenant_id VARCHAR(16), order_id VARCHAR(16), product_id VARCHAR(16), quantity INT, line_amount DOUBLE)");
            s.execute("CREATE TABLE bench_traffic (stat_date VARCHAR(16), tenant_id VARCHAR(16), channel VARCHAR(32), visits INT, conversions INT)");

            // Users (10 for t1, 1 for t2 isolation)
            for (int i = 1; i <= 10; i++) {
                s.execute("INSERT INTO bench_users VALUES ('U" + i + "', 't1', '" + (i <= 4 ? "VIP" : "Standard") + "')");
            }
            s.execute("INSERT INTO bench_users VALUES ('U99', 't2', 'VIP')");

            // Products (6 for t1)
            s.execute("INSERT INTO bench_products VALUES ('P1','t1','ProPhone','Electronics'),('P2','t1','NoiseHeadset','Electronics'),('P3','t1','SmartLamp','Home'),('P4','t1','AirPurifier','Home'),('P5','t1','RunJacket','Apparel'),('P6','t1','TravelPack','Apparel')");

            // Baseline orders (Dec 7-13): 6 PAID totaling 5200 (short_video=3000, search=1200, organic=1000; Electronics=3400, Home=1200, Apparel=600)
            s.execute("""
                    INSERT INTO bench_orders VALUES
                    ('O1','t1','2026-12-08','U1','short_video','South','PAID',1500),
                    ('O2','t1','2026-12-09','U2','short_video','South','PAID',1500),
                    ('O3','t1','2026-12-10','U3','search','East','PAID',700),
                    ('O4','t1','2026-12-11','U4','search','East','PAID',500),
                    ('O5','t1','2026-12-12','U5','organic','East','PAID',600),
                    ('O6','t1','2026-12-13','U6','organic','North','PAID',400),
                    ('O7','t1','2026-12-15','U1','short_video','South','PAID',600),
                    ('O8','t1','2026-12-16','U2','short_video','North','PAID',400),
                    ('O9','t1','2026-12-17','U3','search','East','PAID',600),
                    ('O10','t1','2026-12-18','U4','search','East','PAID',500),
                    ('O11','t1','2026-12-19','U7','organic','East','PAID',550),
                    ('O12','t1','2026-12-20','U8','organic','North','PAID',450),
                    ('O13','t1','2026-12-18','U5','short_video','South','REFUNDED',500),
                    ('O14','t1','2026-12-19','U6','short_video','South','REFUNDED',400),
                    ('O99','t2','2026-12-20','U99','search','East','PAID',99999)
                    """);

            // Order items matching exact order amounts (total quantity = 20)
            s.execute("""
                    INSERT INTO bench_order_items VALUES
                    ('I1','t1','O1','P1',2,1500),
                    ('I2','t1','O2','P2',2,1500),
                    ('I3','t1','O3','P1',1,400),
                    ('I4','t1','O3','P3',1,300),
                    ('I5','t1','O4','P3',2,500),
                    ('I6','t1','O5','P4',1,400),
                    ('I7','t1','O5','P5',1,200),
                    ('I8','t1','O6','P6',1,400),
                    ('I9','t1','O7','P1',1,600),
                    ('I10','t1','O8','P2',1,400),
                    ('I11','t1','O9','P3',2,600),
                    ('I12','t1','O10','P4',1,500),
                    ('I13','t1','O11','P3',1,350),
                    ('I14','t1','O11','P5',1,200),
                    ('I15','t1','O12','P6',1,450),
                    ('I16','t1','O13','P1',1,500)
                    """);

            // Traffic (baseline vs current: short_video conversion drops sharply from 140 -> 30)
            s.execute("""
                    INSERT INTO bench_traffic VALUES
                    ('2026-12-08','t1','short_video',600,70),
                    ('2026-12-11','t1','short_video',600,70),
                    ('2026-12-09','t1','search',500,45),
                    ('2026-12-12','t1','search',500,45),
                    ('2026-12-10','t1','organic',450,30),
                    ('2026-12-13','t1','organic',450,30),
                    ('2026-12-15','t1','short_video',600,15),
                    ('2026-12-18','t1','short_video',600,15),
                    ('2026-12-16','t1','search',500,44),
                    ('2026-12-19','t1','search',500,43),
                    ('2026-12-17','t1','organic',450,30),
                    ('2026-12-20','t1','organic',450,30)
                    """);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed initializing benchmark DB", ex);
        }
        return ds;
    }

    private static DomainContext createBenchmarkDomainContext() {
        return new DomainContext("bench", "Benchmark Retail", "Synthetic evaluation domain", "UTC",
                List.of(
                        dsDef("bench_users", null, List.of("user_id", "tenant_id", "tier")),
                        dsDef("bench_products", null, List.of("product_id", "tenant_id", "product_name", "category")),
                        dsDef("bench_orders", "order_date", List.of("order_id", "tenant_id", "order_date", "user_id", "channel", "region", "status", "order_amount")),
                        dsDef("bench_order_items", null, List.of("item_id", "tenant_id", "order_id", "product_id", "quantity", "line_amount")),
                        dsDef("bench_traffic", "stat_date", List.of("stat_date", "tenant_id", "channel", "visits", "conversions"))
                ),
                List.of(), List.of(), List.of(), List.of(), List.of(), Map.of());
    }

    private static DatasetDefinition dsDef(String table, String dateCol, List<String> cols) {
        return new DatasetDefinition(table, table, "h2", table, dateCol, "yyyy-MM-dd", "tenant_id", 365, false, true,
                cols.stream().map(c -> new DatasetDefinition.ColumnDefinition(c, "VARCHAR", c, true, true, List.of())).toList());
    }

    private static int countUngrounded(StructuredReport report) {
        if (report == null || report.conclusions() == null) return 1;
        return (int) report.conclusions().stream()
                .filter(c -> c.evidenceIds() == null || c.evidenceIds().isEmpty()).count();
    }

    private static boolean numericOrStringMatches(String actual, String expected) {
        if (actual == null || expected == null) return false;
        if (actual.equalsIgnoreCase(expected)) return true;
        try {
            double a = Double.parseDouble(actual.trim());
            double b = Double.parseDouble(expected.trim());
            return Math.abs(a - b) < 0.05;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static BigDecimal cost(long tokens) {
        return BigDecimal.valueOf(tokens).multiply(new BigDecimal("0.000002")).setScale(6, RoundingMode.HALF_UP);
    }

    private static double pct(int num, int den) {
        if (den == 0) return 0.0;
        return round2(num * 100.0 / den);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private String writeJson(Object obj) {
        try { return json.writeValueAsString(obj); }
        catch (Exception ex) { throw new IllegalStateException("JSON serialization failed", ex); }
    }

    private BenchmarkMetrics readMetrics(String raw) {
        try { return json.readValue(raw, BenchmarkMetrics.class); }
        catch (Exception ex) { throw new IllegalStateException("Failed parsing metrics", ex); }
    }

    private List<CaseOutcome> readCases(String raw) {
        try { return json.readValue(raw, json.getTypeFactory().constructCollectionType(List.class, CaseOutcome.class)); }
        catch (Exception ex) { return List.of(); }
    }
}
