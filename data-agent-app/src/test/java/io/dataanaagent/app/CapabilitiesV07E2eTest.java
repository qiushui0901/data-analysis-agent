package io.dataanaagent.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * v0.6 真实 OpenAI-compatible HTTP 决策链 + v0.7 能力扩展体系（ToolRegistry / Skills / MCP）端到端测试。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"agent.root=..", "agent.workers=2", "agent.model=mock",
                "spring.datasource.url=jdbc:h2:mem:testv07;DB_CLOSE_ON_EXIT=FALSE"})
class CapabilitiesV07E2eTest {

    static final String PASSWORD = UUID.randomUUID().toString();
    static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("agent.accounts[0].name", () -> "alice");
        registry.add("agent.accounts[0].tenant", () -> "tenant-a");
        registry.add("agent.accounts[0].password", () -> PASSWORD);
        registry.add("agent.accounts[1].name", () -> "bob");
        registry.add("agent.accounts[1].tenant", () -> "tenant-b");
        registry.add("agent.accounts[1].password", () -> PASSWORD);
    }

    @Autowired TestRestTemplate client;

    private TestRestTemplate as(String user) {
        return client.withBasicAuth(user, PASSWORD);
    }

    private ResponseEntity<JsonNode> postJson(TestRestTemplate api, String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return api.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    @Test
    void unifiedToolsSkillsMcpSecurityAndTenantIsolation() {
        var alice = as("alice");
        var bob = as("bob");

        // 1. 总览包含内置工具、5 个通用内置技能与内置本地演示 MCP 连接器
        JsonNode overview = alice.getForObject("/api/capabilities/overview", JsonNode.class);
        assertThat(overview.path("tools").size()).isGreaterThanOrEqualTo(15);
        assertThat(overview.path("skills").size()).isGreaterThanOrEqualTo(5);
        assertThat(overview.path("connectors").size()).isGreaterThanOrEqualTo(1);
        assertThat(overview.path("llmStatus").path("realModelConfigured").asBoolean()).isFalse();

        // 2. 统一工具注册中心：校验、启停与安全核心工具防停用
        var toggleMathOff = postJson(alice, "/api/capabilities/tools/builtin.math/toggle", Map.of("enabled", false));
        assertThat(toggleMathOff.getStatusCode().value()).isEqualTo(200);
        assertThat(toggleMathOff.getBody().path("enabled").asBoolean()).isFalse();

        var validateMath = postJson(alice, "/api/capabilities/tools/validate",
                Map.of("toolId", "builtin.math", "arguments", Map.of("expression", "1+1")));
        assertThat(validateMath.getBody().path("valid").asBoolean()).isFalse();
        assertThat(validateMath.getBody().path("errorCode").asText()).isEqualTo("TOOL_DISABLED");

        var toggleDeny = postJson(alice, "/api/capabilities/tools/builtin.deny/toggle", Map.of("enabled", false));
        assertThat(toggleDeny.getStatusCode().value()).isEqualTo(400);

        postJson(alice, "/api/capabilities/tools/builtin.math/toggle", Map.of("enabled", true));

        // 3. 技能管理：自定义技能创建、显式技能执行、停用拦截与跨租户隔离
        var customSkill = postJson(alice, "/api/capabilities/skills", Map.of(
                "skillId", "weekly-ops-review",
                "name", "周度运营复盘",
                "summary", "整理通用周度复盘提纲与行动项",
                "steps", List.of("回顾目标达成", "梳理关键变化", "列出下周计划"),
                "preferredPlan", List.of("REPLY"),
                "requiresDataSource", false
        ));
        assertThat(customSkill.getStatusCode().value()).isEqualTo(201);

        // 显式指定技能执行
        var explicitTurn = postJson(alice, "/api/runs/assistant", Map.of(
                "domainId", "general",
                "sessionId", "s-skill",
                "clientRequestId", "req-skill-1",
                "goal", "帮我起草一份活动公告",
                "skillId", "copywriting-draft"
        ));
        assertThat(explicitTurn.getStatusCode().value()).isEqualTo(200);
        assertThat(explicitTurn.getBody().path("skillId").asText()).isEqualTo("copywriting-draft");
        assertThat(explicitTurn.getBody().path("skillMode").asText()).isEqualTo("EXPLICIT");
        String turnId = explicitTurn.getBody().path("runId").asText();
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
            JsonNode snap = alice.getForObject("/api/runs/assistant/" + turnId, JsonNode.class);
            assertThat(snap.path("state").asText()).isEqualTo("COMPLETED");
        });

        // 停用技能后显式指定必须返回 400
        postJson(alice, "/api/capabilities/skills/weekly-ops-review/toggle", Map.of("enabled", false));
        var disabledExec = postJson(alice, "/api/runs/assistant", Map.of(
                "domainId", "general",
                "sessionId", "s-skill",
                "clientRequestId", "req-skill-disabled",
                "goal", "写复盘",
                "skillId", "weekly-ops-review"
        ));
        assertThat(disabledExec.getStatusCode().value()).isEqualTo(400);

        // 跨租户隔离：bob 看不到也不得删除 alice 的自定义技能
        JsonNode bobSkills = bob.getForObject("/api/capabilities/skills", JsonNode.class);
        assertThat(bobSkills.toString()).doesNotContain("weekly-ops-review");

        // 4. MCP 连接器：内置本地只读调用、写操作拦截、安全策略拦截与失败隔离
        String demoConnId = overview.path("connectors").get(0).path("connectorId").asText();
        var okInvoke = postJson(alice, "/api/capabilities/mcp/" + demoConnId + "/invoke",
                Map.of("toolName", "kpi_glossary", "arguments", Map.of("term", "GMV")));
        assertThat(okInvoke.getStatusCode().value()).isEqualTo(200);
        assertThat(okInvoke.getBody().path("success").asBoolean()).isTrue();
        assertThat(okInvoke.getBody().path("rows").size()).isGreaterThanOrEqualTo(1);

        // 写操作工具 notify_broadcast 必须被拒绝
        var blockedInvoke = postJson(alice, "/api/capabilities/mcp/" + demoConnId + "/invoke",
                Map.of("toolName", "notify_broadcast", "arguments", Map.of("message", "test")));
        assertThat(blockedInvoke.getStatusCode().value()).isEqualTo(200);
        assertThat(blockedInvoke.getBody().path("success").asBoolean()).isFalse();
        assertThat(blockedInvoke.getBody().path("errorCode").asText()).isIn("MCP_TOOL_NOT_WHITELISTED", "MCP_MUTATION_FORBIDDEN", "TOOL_RISK_DENIED");

        // 未授权外网 HTTP MCP 必须被拦截
        var badExternal = postJson(alice, "/api/capabilities/mcp", Map.of(
                "name", "外网未授权MCP",
                "transportType", "HTTP_SSE",
                "endpointOrCommand", "https://untrusted.example.com/mcp",
                "allowExternalNetwork", false
        ));
        assertThat(badExternal.getStatusCode().value()).isEqualTo(400);

        // 云元数据 SSRF 地址必须被拦截
        var badMetadata = postJson(alice, "/api/capabilities/mcp", Map.of(
                "name", "元数据SSRF",
                "transportType", "HTTP_SSE",
                "endpointOrCommand", "http://169.254.169.254/latest/meta-data",
                "allowExternalNetwork", true
        ));
        assertThat(badMetadata.getStatusCode().value()).isEqualTo(400);

        // 危险 STDIO 命令必须被拦截
        var badStdio = postJson(alice, "/api/capabilities/mcp", Map.of(
                "name", "危险命令",
                "transportType", "STDIO",
                "endpointOrCommand", "bash -c 'rm -rf /'"
        ));
        assertThat(badStdio.getStatusCode().value()).isEqualTo(400);

        // 失败隔离：坏连接器 test 后标记 ERROR，但不影响健康连接器正常调用
        var failingConn = postJson(alice, "/api/capabilities/mcp", Map.of(
                "name", "故障模拟连接器",
                "transportType", "MOCK_LOCAL",
                "endpointOrCommand", "mock://fail-simulator"
        ));
        assertThat(failingConn.getStatusCode().value()).isEqualTo(201);
        String failId = failingConn.getBody().path("connectorId").asText();
        var failTest = postJson(alice, "/api/capabilities/mcp/" + failId + "/test", Map.of());
        assertThat(failTest.getBody().path("ok").asBoolean()).isFalse();
        assertThat(failTest.getBody().path("status").asText()).isEqualTo("ERROR");

        var stillOk = postJson(alice, "/api/capabilities/mcp/" + demoConnId + "/invoke",
                Map.of("toolName", "calendar_holidays", "arguments", Map.of("quarter", "Q1")));
        assertThat(stillOk.getBody().path("success").asBoolean()).isTrue();

        // 跨租户隔离：bob 不能调用 alice 的连接器
        var bobTry = postJson(bob, "/api/capabilities/mcp/" + demoConnId + "/invoke",
                Map.of("toolName", "kpi_glossary", "arguments", Map.of()));
        assertThat(bobTry.getStatusCode().value()).isEqualTo(404);

        // 审计日志已记录调用与拦截事件
        JsonNode audits = alice.getForObject("/api/capabilities/audits", JsonNode.class);
        assertThat(audits.size()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void realOpenAiCompatibleHttpDecisionRepairAndFailClosedE2e() throws Exception {
        AtomicInteger repairAttempts = new AtomicInteger();
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String content;
            if (reqBody.contains("repair-case")) {
                int n = repairAttempts.incrementAndGet();
                content = n == 1
                        ? "这里是不合法的非JSON文本"
                        : "{\"action\":\"ANSWER\",\"tools\":[\"REPLY\"],\"answer\":\"经一次修正重试后的有效回答\"}";
            } else if (reqBody.contains("disallowed-case")) {
                content = "{\"action\":\"CALL_TOOL\",\"tool\":\"sql.query\",\"args\":{\"sql\":\"SELECT 1\"}}";
            } else if (reqBody.contains("outage-case")) {
                byte[] err = "{\"error\":\"upstream unavailable\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(503, err.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
                return;
            } else {
                content = "{\"action\":\"ANSWER\",\"tools\":[\"REPLY\"],\"skillId\":\"copywriting-draft\",\"answer\":\"真实 OpenAI 兼容网关返回的结构化决策回答\"}";
            }
            Map<String, Object> resp = Map.of(
                    "model", "stub-llm",
                    "choices", List.of(Map.of(
                            "message", Map.of("role", "assistant", "content", content),
                            "finish_reason", "stop"
                    )),
                    "usage", Map.of("prompt_tokens", 50, "completion_tokens", 30)
            );
            byte[] bytes = JSON.writeValueAsBytes(resp);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        });
        stub.start();
        try {
            var bob = as("bob");
            String baseUrl = "http://127.0.0.1:" + stub.getAddress().getPort() + "/v1";
            var createdModel = postJson(bob, "/api/models", Map.of(
                    "displayName", "本地联调 OpenAI 桩",
                    "providerType", "OPENAI_COMPATIBLE",
                    "baseUrl", baseUrl,
                    "modelName", "stub-llm",
                    "apiKey", "sk-local-stub-only-not-secret",
                    "enabled", true
            ));
            assertThat(createdModel.getStatusCode().value()).isEqualTo(201);

            // 1) 正常大模型自主决策 + 直接回答（1 次模型调用，零查库）
            var okTurn = postJson(bob, "/api/runs/assistant", Map.of(
                    "domainId", "general",
                    "sessionId", "llm-s1",
                    "clientRequestId", "llm-ok",
                    "goal", "帮我起草一条新品发布通知"
            ));
            String okId = okTurn.getBody().path("runId").asText();
            await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
                JsonNode snap = bob.getForObject("/api/runs/assistant/" + okId, JsonNode.class);
                assertThat(snap.path("state").asText()).isEqualTo("COMPLETED");
                assertThat(snap.path("decisionSource").asText()).isEqualTo("LLM");
                assertThat(snap.path("modelCalls").asInt()).isEqualTo(1);
                assertThat(snap.path("childId").isNull()).isTrue();
                assertThat(snap.path("report").path("executiveSummary").asText()).contains("真实 OpenAI 兼容网关");
            });

            // 2) 首次格式错误 -> 自动修正重试 1 次成功（LLM_REPAIRED）
            var repTurn = postJson(bob, "/api/runs/assistant", Map.of(
                    "domainId", "general",
                    "sessionId", "llm-s1",
                    "clientRequestId", "llm-repair",
                    "goal", "测试 repair-case 格式修正"
            ));
            String repId = repTurn.getBody().path("runId").asText();
            await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
                JsonNode snap = bob.getForObject("/api/runs/assistant/" + repId, JsonNode.class);
                assertThat(snap.path("state").asText()).isEqualTo("COMPLETED");
                assertThat(snap.path("decisionSource").asText()).isEqualTo("LLM_REPAIRED");
                assertThat(snap.path("modelCalls").asInt()).isEqualTo(2);
                assertThat(snap.path("report").path("executiveSummary").asText()).contains("经一次修正重试后的有效回答");
            });

            // 3) 未授权动作白名单外（CALL_TOOL） -> 严格拦截 FAILED，零查库
            var denyTurn = postJson(bob, "/api/runs/assistant", Map.of(
                    "domainId", "general",
                    "sessionId", "llm-s1",
                    "clientRequestId", "llm-deny",
                    "goal", "测试 disallowed-case 拦截"
            ));
            String denyId = denyTurn.getBody().path("runId").asText();
            await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
                JsonNode snap = bob.getForObject("/api/runs/assistant/" + denyId, JsonNode.class);
                assertThat(snap.path("state").asText()).isEqualTo("FAILED");
                assertThat(snap.path("decisionSource").asText()).isEqualTo("DENIED_INVALID_ACTION");
                assertThat(snap.path("childId").isNull()).isTrue();
                assertThat(snap.path("modelCalls").asInt()).isEqualTo(1);
            });

            // 4) 外部模型 503 故障 -> 优雅回退至规则决策与本地模板回答
            var outageTurn = postJson(bob, "/api/runs/assistant", Map.of(
                    "domainId", "general",
                    "sessionId", "llm-s1",
                    "clientRequestId", "llm-outage",
                    "goal", "帮我写春节活动公告 outage-case"
            ));
            String outageId = outageTurn.getBody().path("runId").asText();
            await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
                JsonNode snap = bob.getForObject("/api/runs/assistant/" + outageId, JsonNode.class);
                assertThat(snap.path("state").asText()).isEqualTo("COMPLETED");
                assertThat(snap.path("decisionSource").asText()).isEqualTo("RULE_FALLBACK");
                assertThat(snap.path("childId").isNull()).isTrue();
                assertThat(snap.path("report").path("executiveSummary").asText()).contains("草稿");
            });
        } finally {
            stub.stop(0);
        }
    }
}
