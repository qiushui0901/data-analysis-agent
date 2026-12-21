package io.dataanaagent.examples;

import io.dataanaagent.plugins.model.MockModelProvider;

public final class DemoModels {
    private DemoModels() {}

    public static MockModelProvider planner() {
        return new MockModelProvider("mock-planner", (model, req) -> {
            String user = req.userPrompt();
            if (user.contains("[clarify]") && !user.contains("userClarification")) {
                return """
                        {"action":"CLARIFY","missing":"scope","question":"需要对比哪两个时间段？"}
                        """;
            }
            boolean isEcom = req.systemPrompt().contains("(id=ecommerce");
            boolean hasEvidence1 = user.contains("evidenceCount: 1");
            boolean hasEvidence2 = user.contains("evidenceCount: 2");
            if (isEcom) {
                if (!hasEvidence1 && !hasEvidence2) {
                    return """
                            {"action":"CALL_TOOL","tool":"sql.query","purpose":"按地区对比 GMV (2026-12-20 vs 2026-12-19)",
                             "plan":["按地区对比 GMV","检查欧洲支付失败率"],
                             "args":{"sql":"SELECT region, SUM(CASE WHEN order_date = '2026-12-20' AND status = 'PAID' THEN order_amount ELSE 0 END) AS current_gmv, SUM(CASE WHEN order_date = '2026-12-19' AND status = 'PAID' THEN order_amount ELSE 0 END) AS baseline_gmv FROM orders WHERE order_date BETWEEN '2026-12-19' AND '2026-12-20' GROUP BY region ORDER BY region"}}
                            """;
                }
                if (hasEvidence1) {
                    return """
                            {"action":"CALL_TOOL","tool":"sql.query","purpose":"统计 12 月 20 日支付成功和失败情况",
                             "args":{"sql":"SELECT payment_status, COUNT(*) AS attempts, SUM(paid_amount) AS settled_usd FROM payments WHERE payment_date = '2026-12-20' GROUP BY payment_status"}}
                            """;
                }
                return "{\"action\":\"FINISH\",\"summary\":\"2026 年 12 月 20 日，欧洲 GMV 比前一天减少 730 美元。同期订单 O1009 出现银行卡支付失败。\"}";
            } else {
                if (!hasEvidence1) {
                    return """
                            {"action":"CALL_TOOL","tool":"sql.query","purpose":"按套餐对比活跃 MRR (2026-12-20 vs 2026-11-30)",
                             "plan":["按套餐对比活跃 MRR"],
                             "args":{"sql":"SELECT plan_tier, SUM(CASE WHEN snapshot_date = '2026-12-20' AND status = 'ACTIVE' THEN monthly_usd ELSE 0 END) AS current_mrr, SUM(CASE WHEN snapshot_date = '2026-11-30' AND status = 'ACTIVE' THEN monthly_usd ELSE 0 END) AS baseline_mrr FROM subscriptions WHERE snapshot_date BETWEEN '2026-11-30' AND '2026-12-20' GROUP BY plan_tier ORDER BY plan_tier"}}
                            """;
                }
                return "{\"action\":\"FINISH\",\"summary\":\"11 月 30 日至 12 月 20 日，活跃 MRR 减少 2,050 美元。企业版流失 2,200 美元，专业版增收 150 美元。\"}";
            }
        });
    }

    public static MockModelProvider reviewer() {
        return new MockModelProvider("mock-reviewer",
                (model, req) -> "{\"status\":\"PASS\",\"issues\":[],\"remainingGoal\":\"\"}");
    }
}
