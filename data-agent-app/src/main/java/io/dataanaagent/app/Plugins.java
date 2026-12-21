package io.dataanaagent.app;

import io.dataanaagent.core.model.*;
import io.dataanaagent.core.sql.SqlSafetyValidator;
import io.dataanaagent.examples.*;
import io.dataanaagent.plugins.model.OpenAiCompatibleModelProvider;
import io.dataanaagent.plugins.tool.csv.CsvH2TableLoader;
import io.dataanaagent.semantic.*;
import io.dataanaagent.spi.domain.DomainProvider;
import io.dataanaagent.spi.model.*;
import io.dataanaagent.spi.tool.AgentTool;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods = false)
public class Plugins {
    @Bean DomainProvider ecommerce(AgentSettings settings) throws IOException {
        return new DeclarativeDomainProvider(YamlSemanticLoader.loadFromDirectory(
                settings.directory().resolve("examples/ecommerce")));
    }

    @Bean DomainProvider saas(AgentSettings settings) throws IOException {
        return new DeclarativeDomainProvider(YamlSemanticLoader.loadFromDirectory(
                settings.directory().resolve("examples/saas")));
    }

    @Bean SqlSafetyValidator validator() { return new SqlSafetyValidator(); }

    @Bean AgentTool sql(AgentSettings settings, SqlSafetyValidator validator) throws IOException {
        var tool = new DomainRoutedSqlTool(validator);
        for (String id : List.of("ecommerce", "saas")) {
            tool.registerDomainDataSource(id, CsvH2TableLoader.loadDirectory(
                    settings.directory().resolve("examples").resolve(id).resolve("data")));
        }
        return tool;
    }

    public record Binding(ModelCapabilities capabilities, ModelProvider provider) {}

    private Binding bind(AgentSettings settings, String alias, String id, ModelProvider provider) {
        return new Binding(new ModelCapabilities(alias, id, 32768, 4096, false, true,
                Set.of("low", "medium", "high"), Set.of(DataClass.SYNTHETIC, DataClass.AGGREGATE),
                4, settings.timeoutMs(), BigDecimal.ONE, BigDecimal.valueOf(3), null), provider);
    }

    private ModelProvider remote(AgentSettings settings) {
        if (settings.planner().equals(settings.reviewer()) || settings.planner().startsWith("mock-")
                || settings.reviewer().startsWith("mock-"))
            throw new IllegalArgumentException("Configure distinct agent.planner and agent.reviewer model IDs");
        return new OpenAiCompatibleModelProvider(new OpenAiCompatibleModelProvider.Config(
                "openai-compatible", settings.baseUrl(), settings.apiKey(),
                java.time.Duration.ofMillis(settings.connectMs())), settings.sendEffort());
    }

    @Bean Binding plannerBinding(AgentSettings s) {
        return bind(s, "planner", s.planner(), s.model().equals("mock") ? dynamicMockPlanner() : remote(s));
    }

    private static ModelProvider dynamicMockPlanner() {
        ModelProvider builtIn = DemoModels.planner();
        return new ModelProvider() {
            @Override public String providerId() { return "mock-planner"; }
            @Override public ModelResponse complete(String modelId, ModelRequest req) {
                String sys = req.systemPrompt();
                if (sys.contains("(id=ecommerce") || sys.contains("(id=saas")) {
                    return builtIn.complete(modelId, req);
                }
                // Schema-driven generic mock fallback for newly uploaded CSV/DB datasources when using default mock mode
                String user = req.userPrompt();
                if (user.contains("evidenceCount: 1") || user.contains("evidenceCount: 2")) {
                    return new ModelResponse(
                            "{\"action\":\"FINISH\",\"summary\":\"已完成对自定义数据源的只读探索与聚合统计，关键结论已关联服务端校验的证据表。\","
                                    + "\"recommendations\":[\"建议在模型管理中心配置真实或本地 OpenAI 兼容模型以启用深度多维下钻与自然语言归因。\"]}",
                            modelId, new ModelUsage(180L, 95L, 0L), "stop", 8L);
                }
                String firstTable = extractFirstTableFromPrompt(sys);
                String firstCol = extractFirstColumnFromPrompt(sys);
                String sql = "SELECT " + firstCol + ", COUNT(*) AS row_count FROM " + firstTable
                        + " GROUP BY " + firstCol + " ORDER BY row_count DESC LIMIT 20";
                String payload = "{\"action\":\"CALL_TOOL\",\"tool\":\"sql.query\",\"purpose\":\"按 " + firstCol
                        + " 统计 " + firstTable + " 分布\",\"plan\":[\"探索表 " + firstTable + " 分布\",\"汇总核心指标\"],"
                        + "\"args\":{\"sql\":\"" + sql.replace("\"", "\\\"") + "\"}}";
                return new ModelResponse(payload, modelId, new ModelUsage(220L, 110L, 0L), "stop", 10L);
            }
        };
    }

    private static String extractFirstTableFromPrompt(String sys) {
        var m = java.util.regex.Pattern.compile("### Datasets\\R- `([a-zA-Z0-9_]+)`").matcher(sys == null ? "" : sys);
        return m.find() ? m.group(1) : "orders";
    }

    private static String extractFirstColumnFromPrompt(String sys) {
        var m = java.util.regex.Pattern.compile("Columns:\\s*([a-zA-Z0-9_]+)\\(").matcher(sys == null ? "" : sys);
        return m.find() ? m.group(1) : "id";
    }

    @Bean Binding reviewerBinding(AgentSettings s) {
        return bind(s, "reviewer", s.reviewer(), s.model().equals("mock") ? DemoModels.reviewer() : remote(s));
    }

    @Bean ModelRegistry registry(List<Binding> bindings) {
        var policy = RoutingPolicy.builder("boot-v1");
        for (var type : ModelTaskType.values()) {
            var aliases = new ArrayList<>(type == ModelTaskType.VERIFY || type == ModelTaskType.SQL_REPAIR
                    ? List.of("reviewer", "planner") : List.of("planner", "reviewer"));
            bindings.stream().map(b -> b.capabilities().alias()).filter(a -> !aliases.contains(a)).forEach(aliases::add);
            policy.route(type, aliases);
        }
        var registry = new ModelRegistry(policy.build());
        var seen = new HashSet<String>();
        for (var binding : bindings) {
            if (!seen.add(binding.capabilities().alias())) throw new IllegalArgumentException("Duplicate model alias");
            registry.register(binding.capabilities(), binding.provider());
        }
        return registry;
    }

    @Bean UsageMonitor usage() { return new UsageMonitor(); }
    @Bean ModelRouter router(ModelRegistry registry, UsageMonitor usage) { return new ModelRouter(registry, usage); }
}
