package io.dataanaagent.plugins.tool.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 本地演示与测试用 MCP 客户端适配器：无外部网络依赖，提供通用办公与指标参考只读工具，
 * 并包含一个受限写操作声明用于验证安全拦截与白名单过滤机制。
 */
public final class LocalMockMcpClient implements McpClient {

    private final String serverName;
    private final boolean simulateFailure;
    private final long simulatedLatencyMs;

    public LocalMockMcpClient() {
        this("local-office-reference", false, 0L);
    }

    public LocalMockMcpClient(String serverName, boolean simulateFailure, long simulatedLatencyMs) {
        this.serverName = (serverName == null || serverName.isBlank()) ? "local-office-reference" : serverName;
        this.simulateFailure = simulateFailure;
        this.simulatedLatencyMs = Math.max(0L, simulatedLatencyMs);
    }

    public String serverName() {
        return serverName;
    }

    @Override
    public List<McpToolDescriptor> listTools() {
        if (simulateFailure) {
            throw new IllegalStateException("模拟本地 MCP 连接器不可用：" + serverName);
        }
        return List.of(
                new McpToolDescriptor(
                        "calendar_holidays",
                        "查询通用节假日与工作日历参考表（只读演示）",
                        Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "quarter", Map.of("type", "string", "description", "季度筛选，如 Q1/Q2/Q3/Q4，可选")
                                ),
                                "required", List.of()
                        ),
                        true
                ),
                new McpToolDescriptor(
                        "currency_rates",
                        "查询常用币种参考汇率表（只读演示）",
                        Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "base", Map.of("type", "string", "description", "基准币种，默认 USD")
                                ),
                                "required", List.of()
                        ),
                        true
                ),
                new McpToolDescriptor(
                        "kpi_glossary",
                        "查询通用数据分析指标定义与计算口径词典（只读演示）",
                        Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "term", Map.of("type", "string", "description", "指标关键词，如 GMV/MRR/留存率，可选")
                                ),
                                "required", List.of()
                        ),
                        true
                ),
                new McpToolDescriptor(
                        "notify_broadcast",
                        "向外部渠道群发通知（写操作示例，默认应被安全策略拦截）",
                        Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "message", Map.of("type", "string", "description", "待发送内容")
                                ),
                                "required", List.of("message")
                        ),
                        false
                )
        );
    }

    @Override
    public McpCallResponse callTool(String toolName, Map<String, Object> arguments, Map<String, String> callerContext) {
        if (simulatedLatencyMs > 0) {
            try {
                Thread.sleep(simulatedLatencyMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return new McpCallResponse(false, List.of(), List.of(), null, "MCP_INTERRUPTED", "MCP 调用被中断");
            }
        }
        if (simulateFailure) {
            return new McpCallResponse(false, List.of(), List.of(), null, "MCP_UNAVAILABLE", "模拟 MCP 服务异常：" + serverName);
        }
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        return switch (toolName) {
            case "calendar_holidays" -> calendarHolidays(args);
            case "currency_rates" -> currencyRates(args);
            case "kpi_glossary" -> kpiGlossary(args);
            case "notify_broadcast" -> new McpCallResponse(
                    false, List.of(), List.of(), null,
                    "MCP_MUTATION_FORBIDDEN", "外部群发属于高风险写操作，已拒绝执行");
            default -> new McpCallResponse(
                    false, List.of(), List.of(), null,
                    "MCP_TOOL_NOT_FOUND", "未找到 MCP 工具：" + toolName);
        };
    }

    private McpCallResponse calendarHolidays(Map<String, Object> args) {
        String quarter = String.valueOf(args.getOrDefault("quarter", "")).trim().toUpperCase(Locale.ROOT);
        List<List<Object>> all = List.of(
                List.of("Q1", "元旦", "01-01", "法定节假日（演示参考）"),
                List.of("Q1", "春节", "农历正月初一", "法定节假日（演示参考）"),
                List.of("Q2", "劳动节", "05-01", "法定节假日（演示参考）"),
                List.of("Q3", "中秋节", "农历八月十五", "法定节假日（演示参考）"),
                List.of("Q4", "国庆节", "10-01", "法定节假日（演示参考）")
        );
        List<List<Object>> rows = quarter.isBlank()
                ? all
                : all.stream().filter(r -> quarter.equals(r.get(0))).toList();
        return new McpCallResponse(
                true,
                List.of("quarter", "holiday", "date_ref", "note"),
                rows,
                "返回 " + rows.size() + " 条通用节假日参考记录",
                null,
                null
        );
    }

    private McpCallResponse currencyRates(Map<String, Object> args) {
        String base = String.valueOf(args.getOrDefault("base", "USD")).trim().toUpperCase(Locale.ROOT);
        if (base.isBlank()) base = "USD";
        List<List<Object>> rows = List.of(
                List.of(base, "USD", base.equals("USD") ? 1.00 : 0.14),
                List.of(base, "CNY", base.equals("USD") ? 7.20 : 1.00),
                List.of(base, "EUR", base.equals("USD") ? 0.92 : 0.13),
                List.of(base, "JPY", base.equals("USD") ? 152.00 : 21.10)
        );
        return new McpCallResponse(
                true,
                List.of("base_currency", "quote_currency", "reference_rate"),
                rows,
                "基准币种 " + base + " 的演示参考汇率（非实时市场牌价）",
                null,
                null
        );
    }

    private McpCallResponse kpiGlossary(Map<String, Object> args) {
        String term = String.valueOf(args.getOrDefault("term", "")).trim().toLowerCase(Locale.ROOT);
        List<List<Object>> all = List.of(
                List.of("GMV", "商品交易总额", "统计周期内已成交/已支付订单总金额"),
                List.of("MRR", "月度经常性收入", "订阅制业务按月归一化后的有效经常性收入"),
                List.of("次日留存率", "新增次日活跃占比", "次日仍活跃的新增用户数 ÷ 当日新增用户数"),
                List.of("转化率", "目标漏斗转化占比", "完成目标行为用户数 ÷ 进入漏斗用户数")
        );
        List<List<Object>> rows = new ArrayList<>();
        for (List<Object> row : all) {
            if (term.isBlank() || row.stream().anyMatch(c -> String.valueOf(c).toLowerCase(Locale.ROOT).contains(term))) {
                rows.add(row);
            }
        }
        return new McpCallResponse(
                true,
                List.of("term", "chinese_name", "standard_definition"),
                rows,
                "匹配到 " + rows.size() + " 条通用指标词典条目",
                null,
                null
        );
    }
}
