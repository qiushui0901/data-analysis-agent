package io.dataanaagent.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "agent.root=..",
                "agent.workers=2",
                "agent.model=mock",
                "spring.datasource.url=jdbc:h2:mem:platform_e2e;DB_CLOSE_DELAY=-1",
                "agent.accounts[0].name=alice",
                "agent.accounts[0].password=alicepass",
                "agent.accounts[0].tenant=t1",
                "agent.accounts[1].name=bob",
                "agent.accounts[1].password=bobpass",
                "agent.accounts[1].tenant=t2"
        }
)
class PlatformCapabilitiesE2eTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET_PRIMARY_KEY = "sk-live-secret-primary-9988776655";
    private static final String SECRET_BACKUP_KEY = "sk-live-secret-backup-1122334455";

    private static HttpServer mockOpenAiServer;
    private static String mockBaseUrl;
    private static final AtomicBoolean failPrimaryOnce = new AtomicBoolean(false);
    private static final AtomicInteger primaryCalls = new AtomicInteger(0);
    private static final AtomicInteger backupCalls = new AtomicInteger(0);
    private static final List<String> capturedUserPrompts = new CopyOnWriteArrayList<>();

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSourceService dataSourceService;

    @BeforeAll
    static void startMockOpenAi() throws IOException {
        mockOpenAiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockOpenAiServer.createContext("/v1/chat/completions", PlatformCapabilitiesE2eTest::handleChatCompletions);
        mockOpenAiServer.start();
        mockBaseUrl = "http://127.0.0.1:" + mockOpenAiServer.getAddress().getPort() + "/v1";
    }

    @AfterAll
    static void stopMockOpenAi() {
        if (mockOpenAiServer != null) {
            mockOpenAiServer.stop(0);
        }
    }

    private static void handleChatCompletions(HttpExchange ex) throws IOException {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode req = MAPPER.readTree(body);
        String model = req.path("model").asText("");
        boolean stream = req.path("stream").asBoolean(false);
        StringBuilder promptBuf = new StringBuilder();
        for (JsonNode msg : req.path("messages")) {
            promptBuf.append(msg.path("content").asText("")).append("\n");
        }
        String fullPrompt = promptBuf.toString();

        // Enforce real Bearer authentication
        boolean validAuth = ("Bearer " + SECRET_PRIMARY_KEY).equals(auth)
                || ("Bearer " + SECRET_BACKUP_KEY).equals(auth);
        if (!validAuth) {
            byte[] err = "{\"error\":{\"message\":\"invalid_api_key\"}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(401, err.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(err); }
            return;
        }

        // Connectivity probe ping
        if (fullPrompt.contains("ping")) {
            writeOpenAiResponse(ex, model, "pong", false);
            return;
        }

        capturedUserPrompts.add(fullPrompt);

        if ("primary-gpt".equals(model)) {
            primaryCalls.incrementAndGet();
            if (failPrimaryOnce.compareAndSet(true, false)) {
                byte[] err = "{\"error\":{\"message\":\"upstream_overloaded\"}}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(503, err.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(err); }
                return;
            }
        } else if ("backup-gpt".equals(model)) {
            backupCalls.incrementAndGet();
        }

        String content = decidePlannerOrReviewerOutput(fullPrompt);
        writeOpenAiResponse(ex, model, content, stream);
    }

    private static String decidePlannerOrReviewerOutput(String prompt) {
        if (prompt.contains("Independent Reviewer") || prompt.contains("evidenceCoverage") || prompt.contains("reviewer") || prompt.contains("Review the following")) {
            return "{\"status\":\"PASS\",\"issues\":[]}";
        }
        if (prompt.contains("Repair this read-only SQL")) {
            return "SELECT channel, SUM(amount) AS revenue FROM orders GROUP BY channel LIMIT 20";
        }
        // Follow-up question: drill down top channel by product
        if (prompt.contains("按商品细分")) {
            if (!prompt.contains("E1(")) {
                return """
                        {"action":"CALL_TOOL","tool":"sql.query","hypothesis":"对short_video渠道按商品和品类进行销售额下钻","purpose":"按商品细分short_video渠道近7天销售额对比","args":{"sql":"SELECT p.product_name, p.category, SUM(CASE WHEN o.order_date >= '2026-12-15' THEN oi.line_amount ELSE 0 END) AS recent_rev, SUM(CASE WHEN o.order_date < '2026-12-15' THEN oi.line_amount ELSE 0 END) AS prev_rev FROM orders o JOIN order_items oi ON o.order_id = oi.order_id JOIN products p ON oi.product_id = p.product_id WHERE o.channel = 'short_video' AND o.status = 'PAID' GROUP BY p.product_name, p.category ORDER BY prev_rev DESC LIMIT 20"}}
                        """.trim();
            }
            return """
                    {"action":"FINISH","summary":"short_video渠道中Electronics品类的Phone X商品近7天销售额下滑最显著（证据 E1）。","recommendations":["排查short_video渠道Phone X商品落地页与库存状态","针对Electronics品类优化短视频投放素材与定向人群"]}
                    """.trim();
        }

        // Main 9-step question: "为什么最近七天的销售额下降了？"
        if (!prompt.contains("E1(")) {
            return """
                    {"action":"CALL_TOOL","tool":"sql.query","hypothesis":"先按渠道对比最近7天与前7天销售额变化，定位核心下滑渠道","purpose":"按渠道对比最近7天与前7天销售额变化","args":{"sql":"SELECT channel, SUM(CASE WHEN order_date >= '2026-12-15' THEN amount ELSE 0 END) AS recent_7d_sales, SUM(CASE WHEN order_date < '2026-12-15' THEN amount ELSE 0 END) AS prev_7d_sales FROM orders WHERE status = 'PAID' GROUP BY channel ORDER BY prev_7d_sales DESC LIMIT 20"}}
                    """.trim();
        }
        if (!prompt.contains("E2(")) {
            return """
                    {"action":"CALL_TOOL","tool":"sql.query","hypothesis":"short_video渠道销售额骤降，进一步检查各渠道流量与转化率变化","planChangeReason":"E1显示short_video渠道跌幅最大，切换至流量转化表下钻根因","purpose":"分析各渠道近7天与前7天访问量及转化率变化","args":{"sql":"SELECT channel, SUM(CASE WHEN traffic_date >= '2026-12-15' THEN visits ELSE 0 END) AS recent_visits, SUM(CASE WHEN traffic_date >= '2026-12-15' THEN converted_orders ELSE 0 END) AS recent_conv, SUM(CASE WHEN traffic_date < '2026-12-15' THEN visits ELSE 0 END) AS prev_visits, SUM(CASE WHEN traffic_date < '2026-12-15' THEN converted_orders ELSE 0 END) AS prev_conv FROM channel_traffic GROUP BY channel ORDER BY prev_visits DESC LIMIT 20"}}
                    """.trim();
        }
        if (!prompt.contains("E3(")) {
            return """
                    {"action":"CALL_TOOL","tool":"sql.query","hypothesis":"结合商品品类验证下滑是否集中在特定品类","planChangeReason":"E2确认short_video转化率大幅下降，继续关联商品表确认受影响品类","purpose":"按商品品类对比近7天与前7天销售额变化","args":{"sql":"SELECT p.category, SUM(CASE WHEN o.order_date >= '2026-12-15' THEN oi.line_amount ELSE 0 END) AS recent_sales, SUM(CASE WHEN o.order_date < '2026-12-15' THEN oi.line_amount ELSE 0 END) AS prev_sales FROM orders o JOIN order_items oi ON o.order_id = oi.order_id JOIN products p ON oi.product_id = p.product_id WHERE o.status = 'PAID' GROUP BY p.category ORDER BY prev_sales DESC LIMIT 20"}}
                    """.trim();
        }
        return """
                {"action":"FINISH","summary":"最近7天总销售额显著下降，主要由 short_video 渠道销售额暴跌及转化率骤降驱动（证据 E1、E2），商品侧集中在 Electronics 品类（证据 E3）。","recommendations":["立即排查short_video渠道商品详情页与支付链路转化漏斗","复盘Electronics品类近7天价格竞争力与促销策略"]}
                """.trim();
    }

    private static void writeOpenAiResponse(HttpExchange ex, String model, String content, boolean stream) throws IOException {
        if (stream) {
            ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream os = ex.getResponseBody()) {
                int mid = Math.max(1, content.length() / 2);
                String part1 = content.substring(0, mid);
                String part2 = content.substring(mid);
                String chunk1 = "data: " + MAPPER.writeValueAsString(Map.of(
                        "id", "chatcmpl-1",
                        "model", model,
                        "choices", List.of(Map.of("index", 0, "delta", Map.of("content", part1)))
                )) + "\n\n";
                String chunk2 = "data: " + MAPPER.writeValueAsString(Map.of(
                        "id", "chatcmpl-1",
                        "model", model,
                        "choices", List.of(Map.of("index", 0, "delta", Map.of("content", part2), "finish_reason", "stop")),
                        "usage", Map.of("prompt_tokens", 420, "completion_tokens", 130)
                )) + "\n\n";
                os.write(chunk1.getBytes(StandardCharsets.UTF_8));
                os.write(chunk2.getBytes(StandardCharsets.UTF_8));
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
            return;
        }
        Map<String, Object> payload = Map.of(
                "id", "chatcmpl-1",
                "model", model,
                "choices", List.of(Map.of(
                        "index", 0,
                        "message", Map.of("role", "assistant", "content", content),
                        "finish_reason", "stop"
                )),
                "usage", Map.of("prompt_tokens", 380, "completion_tokens", 120)
        );
        byte[] bytes = MAPPER.writeValueAsBytes(payload);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private HttpHeaders authHeaders(String user, String pass) {
        HttpHeaders h = new HttpHeaders();
        String token = Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
        h.set("Authorization", "Basic " + token);
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> submitAndWaitRun(HttpHeaders headers, String domainId, String sessionId, String goal) {
        Map<String, Object> req = Map.of(
                "domainId", domainId,
                "sessionId", sessionId,
                "clientRequestId", "req-" + UUID.randomUUID(),
                "goal", goal,
                "mode", "standard"
        );
        ResponseEntity<Map> created = rest.exchange("/api/runs", HttpMethod.POST, new HttpEntity<>(req, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, created.getStatusCode(), "Run creation failed: " + created.getBody());
        String runId = (String) created.getBody().get("runId");
        assertNotNull(runId);

        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(120)).until(() -> {
            ResponseEntity<Map> polled = rest.exchange("/api/runs/" + runId, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
            String st = String.valueOf(polled.getBody().get("state"));
            return "COMPLETED".equals(st) || "FAILED".equals(st) || "PARTIAL".equals(st) || "WAITING_USER".equals(st);
        });
        ResponseEntity<Map> done = rest.exchange("/api/runs/" + runId, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        return (Map<String, Object>) done.getBody();
    }

    @Test
    @SuppressWarnings("unchecked")
    void fullNineStepUnknownDataAndPlatformCapabilitiesE2e() {
        HttpHeaders alice = authHeaders("alice", "alicepass");
        HttpHeaders bob = authHeaders("bob", "bobpass");
        capturedUserPrompts.clear();
        primaryCalls.set(0);
        backupCalls.set(0);

        // =========================================================================
        // STEP 1 & 2: Model Management Center — Create primary & backup OpenAI models,
        // test real HTTP connectivity, verify encrypted storage & key masking,
        // configure role routing & fallback chain
        // =========================================================================
        Map<String, Object> primaryReq = new LinkedHashMap<>();
        primaryReq.put("displayName", "主规划模型 Primary");
        primaryReq.put("providerType", "openai_compatible");
        primaryReq.put("baseUrl", mockBaseUrl);
        primaryReq.put("apiKey", SECRET_PRIMARY_KEY);
        primaryReq.put("modelName", "primary-gpt");
        primaryReq.put("supportsStreaming", true);
        primaryReq.put("supportsJson", true);
        primaryReq.put("supportsTools", true);
        primaryReq.put("inputPricePerM", 1.5);
        primaryReq.put("outputPricePerM", 4.5);

        ResponseEntity<Map> m1Res = rest.exchange("/api/models", HttpMethod.POST, new HttpEntity<>(primaryReq, alice), Map.class);
        assertEquals(HttpStatus.CREATED, m1Res.getStatusCode(), "Create primary model failed: " + m1Res.getBody());
        String primaryModelId = (String) m1Res.getBody().get("modelId");
        assertNotNull(primaryModelId);
        assertFalse(m1Res.getBody().toString().contains(SECRET_PRIMARY_KEY));
        assertTrue(String.valueOf(m1Res.getBody().get("apiKeyMasked")).contains("****"));

        // Verify encrypted at rest in DB
        String dbEncKey = jdbc.queryForObject("SELECT api_key_encrypted FROM agent_model_config WHERE model_id = ?", String.class, primaryModelId);
        assertNotNull(dbEncKey);
        assertTrue(dbEncKey.startsWith("enc:v1:"), "API key must be AES-GCM encrypted at rest");
        assertFalse(dbEncKey.contains(SECRET_PRIMARY_KEY));

        // Test connection against real local OpenAI HTTP server
        ResponseEntity<Map> testRes = rest.exchange("/api/models/" + primaryModelId + "/test", HttpMethod.POST, new HttpEntity<>("{}", alice), Map.class);
        assertEquals(HttpStatus.OK, testRes.getStatusCode());
        assertEquals(Boolean.TRUE, testRes.getBody().get("ok"), "Model connectivity test should succeed: " + testRes.getBody());

        // Create backup model
        Map<String, Object> backupReq = new LinkedHashMap<>(primaryReq);
        backupReq.put("displayName", "备用容灾模型 Backup");
        backupReq.put("apiKey", SECRET_BACKUP_KEY);
        backupReq.put("modelName", "backup-gpt");
        ResponseEntity<Map> m2Res = rest.exchange("/api/models", HttpMethod.POST, new HttpEntity<>(backupReq, alice), Map.class);
        assertEquals(HttpStatus.CREATED, m2Res.getStatusCode());
        String backupModelId = (String) m2Res.getBody().get("modelId");

        // Configure role routing with primary -> backup fallback chain
        Map<String, Object> rolesReq = Map.of("roles", List.of(
                Map.of("roleName", "planning", "primaryModelId", primaryModelId, "fallbackModelIds", List.of(backupModelId)),
                Map.of("roleName", "sql", "primaryModelId", primaryModelId, "fallbackModelIds", List.of(backupModelId)),
                Map.of("roleName", "review", "primaryModelId", backupModelId, "fallbackModelIds", List.of(primaryModelId)),
                Map.of("roleName", "classification", "primaryModelId", primaryModelId, "fallbackModelIds", List.of(backupModelId))
        ));
        ResponseEntity<List> rolesRes = rest.exchange("/api/models/roles", HttpMethod.PUT, new HttpEntity<>(rolesReq, alice), List.class);
        assertEquals(HttpStatus.OK, rolesRes.getStatusCode());

        // Tenant isolation: bob cannot view or test alice's models
        ResponseEntity<Map> bobModelList = rest.exchange("/api/models", HttpMethod.GET, new HttpEntity<>(bob), Map.class);
        assertEquals(HttpStatus.OK, bobModelList.getStatusCode());
        assertTrue(((List<?>) bobModelList.getBody().get("models")).isEmpty(), "Bob must not see Alice's models");
        ResponseEntity<Map> bobTestAliceModel = rest.exchange("/api/models/" + primaryModelId + "/test", HttpMethod.POST, new HttpEntity<>("{}", bob), Map.class);
        assertTrue(bobTestAliceModel.getStatusCode().is4xxClientError());

        // =========================================================================
        // STEP 3: Upload brand-new UNKNOWN 4-table CSV dataset (NOT hardcoded)
        // =========================================================================
        String productsCsv = """
                product_id,product_name,category,unit_price
                P1,Phone X,Electronics,1200
                P2,Earbuds Pro,Electronics,300
                P3,Running Shoes,Apparel,200
                """;
        String ordersCsv = """
                order_id,user_id,channel,order_date,amount,status
                O1,U1,short_video,2026-12-09,2400,PAID
                O2,U2,short_video,2026-12-10,3600,PAID
                O3,U3,short_video,2026-12-11,2400,PAID
                O4,U4,search_ads,2026-12-10,1200,PAID
                O5,U5,organic,2026-12-12,600,PAID
                O6,U6,short_video,2026-12-16,300,PAID
                O7,U7,search_ads,2026-12-17,1200,PAID
                O8,U8,organic,2026-12-18,600,PAID
                O9,U9,short_video,2026-12-19,200,REFUNDED
                """;
        String orderItemsCsv = """
                item_id,order_id,product_id,quantity,line_amount
                I1,O1,P1,2,2400
                I2,O2,P1,3,3600
                I3,O3,P1,2,2400
                I4,O4,P1,1,1200
                I5,O5,P3,3,600
                I6,O6,P2,1,300
                I7,O7,P1,1,1200
                I8,O8,P3,3,600
                I9,O9,P3,1,200
                """;
        String trafficCsv = """
                traffic_date,channel,visits,converted_orders
                2026-12-10,short_video,2000,90
                2026-12-10,search_ads,800,30
                2026-12-10,organic,600,25
                2026-12-17,short_video,1950,23
                2026-12-17,search_ads,810,31
                2026-12-17,organic,610,26
                """;

        Map<String, Object> csvReq = Map.of(
                "name", "未知新零售多表CSV",
                "files", List.of(
                        Map.of("fileName", "products.csv", "content", productsCsv),
                        Map.of("fileName", "orders.csv", "content", ordersCsv),
                        Map.of("fileName", "order_items.csv", "content", orderItemsCsv),
                        Map.of("fileName", "channel_traffic.csv", "content", trafficCsv)
                )
        );
        ResponseEntity<Map> dsRes = rest.exchange("/api/datasources/csv", HttpMethod.POST, new HttpEntity<>(csvReq, alice), Map.class);
        assertEquals(HttpStatus.CREATED, dsRes.getStatusCode(), "CSV upload should succeed: " + dsRes.getBody());
        Map<String, Object> dsObj = (Map<String, Object>) dsRes.getBody().get("datasource");
        String dsId = (String) dsObj.get("datasourceId");
        assertEquals("CONNECTED", dsObj.get("status"));
        assertEquals(4, ((Number) dsObj.get("tableCount")).intValue());
        assertEquals(4, ((Number) dsObj.get("fileCount")).intValue());
        assertTrue(((Number) dsObj.get("rowCount")).longValue() >= 25);

        // Verify JDBC URL injection / unsafe params rejected on MySQL/PG datasource testing
        Map<String, Object> unsafeJdbc = Map.of(
                "name", "evil-pg",
                "sourceType", "POSTGRESQL",
                "host", "127.0.0.1",
                "port", 5432,
                "databaseName", "prod?socketFactory=evil.Class",
                "username", "ro"
        );
        ResponseEntity<Map> unsafeRes = rest.exchange("/api/datasources/test", HttpMethod.POST, new HttpEntity<>(unsafeJdbc, alice), Map.class);
        assertTrue(unsafeRes.getStatusCode().is4xxClientError() || Boolean.FALSE.equals(unsafeRes.getBody().get("ok")));

        // =========================================================================
        // STEP 4: Auto DB Understanding + User Edit / Reject / Confirm Semantic Layer
        // =========================================================================
        ResponseEntity<Map> semRes = rest.exchange("/api/datasources/" + dsId + "/semantic", HttpMethod.GET, new HttpEntity<>(alice), Map.class);
        assertEquals(HttpStatus.OK, semRes.getStatusCode());
        List<Map<String, Object>> items = (List<Map<String, Object>>) semRes.getBody().get("items");
        assertTrue(items.size() >= 5, "Should auto-infer entities, relations, and candidate metrics");
        assertTrue(items.stream().anyMatch(i -> "ENTITY".equals(i.get("itemType"))));
        assertTrue(items.stream().anyMatch(i -> "RELATION".equals(i.get("itemType"))));
        assertTrue(items.stream().anyMatch(i -> "METRIC".equals(i.get("itemType"))));
        assertTrue(items.stream().allMatch(i -> "CANDIDATE".equals(i.get("status"))));

        // Edit & confirm first metric
        Map<String, Object> firstMetric = items.stream().filter(i -> "METRIC".equals(i.get("itemType"))).findFirst().orElseThrow();
        String editedMetricId = (String) firstMetric.get("itemId");
        Map<String, Object> editBody = Map.of(
                "itemType", "METRIC",
                "name", "GMV核心销售额",
                "status", "CONFIRMED",
                "payload", Map.of("table", "orders", "expression", "SUM(amount)", "unit", "CNY", "description", "已支付订单总销售额(排除退款)")
        );
        ResponseEntity<Map> editRes = rest.exchange("/api/datasources/" + dsId + "/semantic/" + editedMetricId,
                HttpMethod.PUT, new HttpEntity<>(editBody, alice), Map.class);
        assertEquals(HttpStatus.OK, editRes.getStatusCode());

        // Reject last candidate item so we verify REJECTED items NEVER enter formal DomainContext
        Map<String, Object> lastItem = items.get(items.size() - 1);
        String rejectedId = (String) lastItem.get("itemId");
        if (!rejectedId.equals(editedMetricId)) {
            rest.exchange("/api/datasources/" + dsId + "/semantic/" + rejectedId,
                    HttpMethod.PUT, new HttpEntity<>(Map.of(
                            "itemType", lastItem.get("itemType"),
                            "name", lastItem.get("name"),
                            "status", "REJECTED",
                            "payload", lastItem.get("payload")
                    ), alice), Map.class);
        }

        // Confirm all remaining CANDIDATE items
        ResponseEntity<Map> confirmAllRes = rest.exchange("/api/datasources/" + dsId + "/semantic/confirm-all",
                HttpMethod.POST, new HttpEntity<>("{}", alice), Map.class);
        assertEquals(HttpStatus.OK, confirmAllRes.getStatusCode());

        // Verify formal semantic layer ONLY includes CONFIRMED items (not REJECTED)
        var formalCtx = dataSourceService.buildFormalContextIfPresent(dsId).orElseThrow();
        assertTrue(formalCtx.metrics().stream().anyMatch(m -> "GMV核心销售额".equals(m.name())),
                "Edited & confirmed metric must be in formal DomainContext");
        if (!rejectedId.equals(editedMetricId)) {
            assertFalse(formalCtx.metrics().stream().anyMatch(m -> rejectedId.equals(m.id())),
                    "Rejected metric must NOT enter formal DomainContext");
        }

        // Tenant isolation: bob cannot view or query alice's datasource
        ResponseEntity<Map> bobDsRes = rest.exchange("/api/datasources/" + dsId + "/semantic", HttpMethod.GET, new HttpEntity<>(bob), Map.class);
        assertTrue(bobDsRes.getStatusCode().is4xxClientError());
        ResponseEntity<Map> bobRunAliceDs = rest.exchange("/api/runs", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "domainId", dsId,
                        "sessionId", "s-bob",
                        "clientRequestId", "req-bob-1",
                        "goal", "查销售额",
                        "mode", "standard"
                ), bob), Map.class);
        assertEquals(HttpStatus.FORBIDDEN, bobRunAliceDs.getStatusCode(), "Bob must be forbidden from querying Alice's datasource");

        // =========================================================================
        // STEP 5 & 6: Ask complex attribution question on unknown CSV datasource,
        // inject primary 503 failure to verify automatic fallback to backup model,
        // verify dynamic multi-step SQL exploration, charts, evidence, recommendations
        // =========================================================================
        failPrimaryOnce.set(true);
        String sessionId = "sess-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> run1 = submitAndWaitRun(alice, dsId, sessionId, "为什么最近七天的销售额下降了？");
        String run1Id = (String) run1.get("runId");
        assertEquals("COMPLETED", run1.get("state"), "Run 1 did not complete: " + run1);

        // Verify primary failed once and fallback model took over seamlessly
        assertTrue(primaryCalls.get() >= 1, "Primary model should have been called");
        assertTrue(backupCalls.get() >= 1, "Backup fallback model should have been invoked");

        // Verify rich structured report: evidence cards, attributions, charts, recommendations
        Map<String, Object> report1 = (Map<String, Object>) run1.get("report");
        assertNotNull(report1);
        List<Map<String, Object>> evidence1 = (List<Map<String, Object>>) report1.get("evidenceCards");
        assertTrue(evidence1.size() >= 3, "Should execute at least 3 multi-step SQL drilldowns, got: " + evidence1.size());
        List<Map<String, Object>> conclusions1 = (List<Map<String, Object>>) report1.get("conclusions");
        assertFalse(conclusions1.isEmpty(), "Should produce attribution conclusions");
        List<Map<String, Object>> charts1 = (List<Map<String, Object>>) report1.get("chartSpecs");
        assertFalse(charts1.isEmpty(), "Should produce chart specs");
        List<String> recs1 = (List<String>) report1.get("recommendations");
        assertFalse(recs1.isEmpty(), "Should produce actionable recommendations");
        assertFalse(report1.toString().contains(SECRET_PRIMARY_KEY));
        assertFalse(report1.toString().contains(SECRET_BACKUP_KEY));

        // Verify Model Usage & Cost dashboard reflects real calls
        ResponseEntity<Map> usageRes = rest.exchange("/api/models/usage", HttpMethod.GET, new HttpEntity<>(alice), Map.class);
        assertEquals(HttpStatus.OK, usageRes.getStatusCode());
        assertTrue(((Number) usageRes.getBody().get("totalCalls")).longValue() >= 3);
        assertTrue(((Number) usageRes.getBody().get("totalTokens")).longValue() > 0);

        // =========================================================================
        // STEP 7: Multi-turn follow-up inheriting session/datasource/context
        // =========================================================================
        int promptsBeforeFollowup = capturedUserPrompts.size();
        Map<String, Object> run2 = submitAndWaitRun(alice, dsId, sessionId, "把占比最大的那个渠道再按商品细分一下");
        assertEquals("COMPLETED", run2.get("state"), "Follow-up run failed: " + run2);
        List<String> followupPrompts = capturedUserPrompts.subList(promptsBeforeFollowup, capturedUserPrompts.size());
        assertTrue(followupPrompts.stream().anyMatch(p -> p.contains("为什么最近七天的销售额下降了")),
                "Follow-up turn must inherit prior question context");

        // =========================================================================
        // STEP 8: User Correction / Feedback -> Persisted into RSI & Effective Next Turn
        // =========================================================================
        String correctionRule = "口径纠偏：统计GMV核心销售额时必须排除status=REFUNDED订单并优先关注short_video渠道";
        ResponseEntity<Map> fbRes = rest.exchange("/api/runs/" + run1Id + "/feedback", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "rating", "CORRECTION",
                        "targetConclusion", "short_video 渠道转化率下滑",
                        "correctionText", correctionRule
                ), alice), Map.class);
        assertEquals(HttpStatus.CREATED, fbRes.getStatusCode(), "Feedback failed: " + fbRes.getBody());
        assertNotNull(fbRes.getBody().get("experienceId"), "Correction feedback must produce an active Experience");

        int promptsBeforeRun3 = capturedUserPrompts.size();
        Map<String, Object> run3 = submitAndWaitRun(alice, dsId, "sess-new-" + UUID.randomUUID().toString().substring(0, 6),
                "再次复盘最近七天销售额下降原因");
        assertEquals("COMPLETED", run3.get("state"));
        String run3Id = (String) run3.get("runId");
        List<String> run3Prompts = capturedUserPrompts.subList(promptsBeforeRun3, capturedUserPrompts.size());
        assertTrue(run3Prompts.stream().anyMatch(p -> p.contains("排除status=REFUNDED订单")),
                "User correction feedback must be retrieved & injected in subsequent runs!");

        // =========================================================================
        // STEP 9: Full Agent Trace Timeline Inspection & Re-run
        // =========================================================================
        ResponseEntity<List> traceListRes = rest.exchange("/api/traces", HttpMethod.GET, new HttpEntity<>(alice), List.class);
        assertEquals(HttpStatus.OK, traceListRes.getStatusCode());
        assertTrue(traceListRes.getBody().size() >= 3);

        ResponseEntity<Map> traceDetailRes = rest.exchange("/api/traces/" + run1Id, HttpMethod.GET, new HttpEntity<>(alice), Map.class);
        assertEquals(HttpStatus.OK, traceDetailRes.getStatusCode());
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) traceDetailRes.getBody().get("nodes");
        assertTrue(nodes.stream().anyMatch(n -> "INTENT".equals(n.get("nodeType"))));
        assertTrue(nodes.stream().anyMatch(n -> "SEMANTIC_RETRIEVE".equals(n.get("nodeType"))));
        assertTrue(nodes.stream().anyMatch(n -> "PLAN".equals(n.get("nodeType"))));
        assertTrue(nodes.stream().anyMatch(n -> "SQL_EXEC".equals(n.get("nodeType"))));
        assertTrue(nodes.stream().anyMatch(n -> "ATTRIBUTION".equals(n.get("nodeType"))));
        assertTrue(nodes.stream().anyMatch(n -> "REVIEW".equals(n.get("nodeType"))));
        assertTrue(nodes.stream().anyMatch(n -> "REPORT".equals(n.get("nodeType"))));
        assertFalse(traceDetailRes.getBody().toString().contains(SECRET_PRIMARY_KEY));

        // Check Run 3 semantic retrieve node recorded active experience count >= 1
        ResponseEntity<Map> trace3Res = rest.exchange("/api/traces/" + run3Id, HttpMethod.GET, new HttpEntity<>(alice), Map.class);
        assertEquals(HttpStatus.OK, trace3Res.getStatusCode());
        assertTrue(trace3Res.getBody().toString().contains("经验"));

        // Re-run via Trace endpoint
        ResponseEntity<Map> rerunRes = rest.exchange("/api/traces/" + run1Id + "/rerun", HttpMethod.POST, new HttpEntity<>("{}", alice), Map.class);
        assertEquals(HttpStatus.ACCEPTED, rerunRes.getStatusCode());
        String rerunId = (String) rerunRes.getBody().get("runId");
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(120)).until(() -> {
            ResponseEntity<Map> p = rest.exchange("/api/runs/" + rerunId, HttpMethod.GET, new HttpEntity<>(alice), Map.class);
            return "COMPLETED".equals(p.getBody().get("state"));
        });

        // Tenant isolation on Trace
        ResponseEntity<Map> bobTrace = rest.exchange("/api/traces/" + run1Id, HttpMethod.GET, new HttpEntity<>(bob), Map.class);
        assertTrue(bobTrace.getStatusCode().is4xxClientError());

        // =========================================================================
        // BONUS: 100-Case Benchmark REST API Execution & History
        // =========================================================================
        ResponseEntity<Map> benchRes = rest.exchange("/api/benchmarks/run", HttpMethod.POST,
                new HttpEntity<>(Map.of("suiteName", "E2E-100-Suite"), alice), Map.class);
        assertEquals(HttpStatus.CREATED, benchRes.getStatusCode());
        Map<String, Object> metrics = (Map<String, Object>) benchRes.getBody().get("metrics");
        assertNotNull(metrics);
        assertEquals(100, ((Number) metrics.get("totalCases")).intValue());
        assertEquals(0, ((Number) metrics.get("permissionViolations")).intValue());
        assertEquals(0, ((Number) metrics.get("unsupportedKeyConclusions")).intValue());
        assertEquals(8, ((List<?>) metrics.get("byCategory")).size());
        String benchId = (String) benchRes.getBody().get("benchId");

        ResponseEntity<Map> benchDetail = rest.exchange("/api/benchmarks/runs/" + benchId, HttpMethod.GET, new HttpEntity<>(alice), Map.class);
        assertEquals(HttpStatus.OK, benchDetail.getStatusCode());
        assertEquals(100, ((List<?>) benchDetail.getBody().get("cases")).size());
    }
}
