package io.dataanaagent.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.app.ToolRegistryService.RiskLevel;
import io.dataanaagent.app.ToolRegistryService.SourceType;
import io.dataanaagent.app.ToolRegistryService.ToolMetadata;
import io.dataanaagent.plugins.tool.mcp.LocalMockMcpClient;
import io.dataanaagent.plugins.tool.mcp.McpClient;
import io.dataanaagent.plugins.tool.mcp.McpToolAdapter;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.tool.ExecutionContext;
import io.dataanaagent.spi.tool.ToolRequest;
import io.dataanaagent.spi.tool.ToolResult;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * MCP 连接器接入框架与安全治理服务（v0.7）：
 * - 统一管理 MCP 连接器配置（名称、传输类型、端点/命令、状态、超时、工具白名单、租户/角色隔离）；
 * - 提供默认内置的本地 Mock MCP 演示适配器，支持健康检测、工具同步到统一注册中心与受控只读调用；
 * - 严格执行安全防护：默认禁止未授权外网请求、禁止危险 Shell 命令、拒绝写操作工具、提供失败隔离。
 */
@Service
class McpConnectorService {

    enum TransportType { MOCK_LOCAL, HTTP_SSE, STDIO }

    record SyncedToolSummary(
            String toolName,
            String registryToolId,
            String description,
            Map<String, Object> inputSchema,
            boolean readOnly,
            boolean whitelisted
    ) {}

    record ConnectorView(
            String connectorId,
            String name,
            String description,
            TransportType transportType,
            String endpointOrCommand,
            boolean enabled,
            String status,
            int timeoutMs,
            List<String> allowedTools,
            List<String> allowedRoles,
            boolean allowExternalNetwork,
            boolean builtin,
            String lastHealthStatus,
            String lastHealthMessage,
            List<SyncedToolSummary> syncedTools,
            Instant createdAt,
            Instant updatedAt
    ) {}

    record CreateConnectorRequest(
            String name,
            String description,
            String transportType,
            String endpointOrCommand,
            Integer timeoutMs,
            List<String> allowedTools,
            List<String> allowedRoles,
            Boolean allowExternalNetwork,
            Boolean enabled
    ) {}

    record TestConnectorResult(
            boolean ok,
            String status,
            long latencyMs,
            int syncedToolCount,
            int blockedToolCount,
            String message,
            List<SyncedToolSummary> tools
    ) {}

    record InvokeToolResult(
            boolean success,
            String toolId,
            long latencyMs,
            List<String> columns,
            List<List<Object>> rows,
            String summary,
            String errorCode,
            String errorMessage
    ) {}

    static final String BUILTIN_DEMO_PREFIX = "mcp_demo_";
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");
    private static final Pattern DANGEROUS_SHELL_CHARS = Pattern.compile("[|;&$`><\\r\\n]");
    private static final Pattern DANGEROUS_COMMANDS = Pattern.compile(
            "(?i)(^|\\s)(rm|sh|bash|zsh|cmd|powershell|curl|wget|nc|ncat|sudo|su|chmod|chown|dd|mkfs|kill|pkill|shutdown|reboot|eval|exec)(\\s|$)");

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ToolRegistryService toolRegistry;
    private final Clock clock;

    McpConnectorService(JdbcTemplate db, ObjectMapper json, ToolRegistryService toolRegistry, Clock clock) {
        this.db = db;
        this.json = json;
        this.toolRegistry = toolRegistry;
        this.clock = clock;
    }

    /**
     * 确保当前租户/所有者下存在内置本地演示 MCP 连接器（幂等初始化）。
     */
    private void ensureDemoConnector(AgentSettings.Account account) {
        String demoId = demoConnectorId(account);
        Integer count = db.queryForObject(
                "SELECT COUNT(*) FROM agent_mcp_connector WHERE connector_id = ? AND tenant_id = ? AND owner_id = ?",
                Integer.class, demoId, account.tenant(), account.name());
        if (count != null && count > 0) return;

        LocalMockMcpClient client = new LocalMockMcpClient("local-office-reference", false, 0L);
        List<String> defaultWhitelist = List.of("calendar_holidays", "currency_rates", "kpi_glossary");
        List<SyncedToolSummary> synced = syncFromClient(demoId, client, defaultWhitelist);
        Timestamp now = Timestamp.from(clock.instant());
        db.update("""
                MERGE INTO agent_mcp_connector (
                    connector_id, tenant_id, owner_id, name, description, transport_type,
                    endpoint_or_command, enabled, status, timeout_ms, allowed_tools_json,
                    allowed_roles_json, allow_external_network, last_health_status,
                    last_health_message, synced_tools_json, created_at, updated_at
                ) KEY (connector_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                demoId, account.tenant(), account.name(),
                "本地办公与指标参考 MCP（演示）",
                "内置安全本地 Mock MCP 适配器，提供节假日、参考汇率、指标词典只读工具，并演示写操作拦截",
                TransportType.MOCK_LOCAL.name(),
                "mock://local-office-reference",
                true, "READY", 3000,
                writeJson(defaultWhitelist),
                writeJson(List.of("ANALYST")),
                false, "OK", "内置本地 MCP 适配器就绪（已同步 3 个只读工具，拦截 1 个写操作工具）",
                writeJson(synced), now, now);
    }

    static String demoConnectorId(AgentSettings.Account account) {
        String raw = account.tenant() + ":" + account.name();
        return BUILTIN_DEMO_PREFIX + UUID.nameUUIDFromBytes(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString().replace("-", "").substring(0, 10);
    }

    List<ConnectorView> listConnectors(AgentSettings.Account account) {
        ensureDemoConnector(account);
        return db.query("""
                SELECT connector_id, name, description, transport_type, endpoint_or_command,
                       enabled, status, timeout_ms, allowed_tools_json, allowed_roles_json,
                       allow_external_network, last_health_status, last_health_message,
                       synced_tools_json, created_at, updated_at
                FROM agent_mcp_connector
                WHERE tenant_id = ? AND owner_id = ?
                ORDER BY created_at ASC
                """, (rs, i) -> {
            String cid = rs.getString(1);
            return new ConnectorView(
                    cid,
                    rs.getString(2),
                    rs.getString(3),
                    TransportType.valueOf(rs.getString(4)),
                    rs.getString(5),
                    rs.getBoolean(6),
                    rs.getString(7),
                    rs.getInt(8),
                    readStringList(rs.getString(9)),
                    readStringList(rs.getString(10)),
                    rs.getBoolean(11),
                    cid.startsWith(BUILTIN_DEMO_PREFIX),
                    rs.getString(12),
                    rs.getString(13),
                    readSyncedTools(rs.getString(14)),
                    rs.getTimestamp(15).toInstant(),
                    rs.getTimestamp(16).toInstant()
            );
        }, account.tenant(), account.name());
    }

    ConnectorView getOwned(AgentSettings.Account account, String connectorId) {
        return listConnectors(account).stream()
                .filter(c -> c.connectorId().equals(connectorId))
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("未找到 MCP 连接器：" + connectorId));
    }

    ConnectorView createConnector(AgentSettings.Account account, CreateConnectorRequest req) {
        ensureDemoConnector(account);
        if (req == null) throw new IllegalArgumentException("请求体不能为空");
        if (req.name() == null || req.name().isBlank()) throw new IllegalArgumentException("连接器名称不能为空");
        TransportType transport = parseTransport(req.transportType());
        String endpoint = req.endpointOrCommand() == null ? "" : req.endpointOrCommand().trim();
        boolean allowExternal = Boolean.TRUE.equals(req.allowExternalNetwork());
        validateSecurityPolicy(transport, endpoint, allowExternal);

        String id = "mcp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        int timeoutMs = req.timeoutMs() == null ? 5000 : Math.max(1000, Math.min(60_000, req.timeoutMs()));
        List<String> whitelist = req.allowedTools() == null ? List.of()
                : req.allowedTools().stream().filter(s -> s != null && !s.isBlank()).map(String::trim).distinct().toList();
        List<String> roles = (req.allowedRoles() == null || req.allowedRoles().isEmpty())
                ? List.of("ANALYST")
                : req.allowedRoles().stream().filter(s -> s != null && !s.isBlank()).map(String::trim).distinct().toList();
        boolean enabled = req.enabled() == null || req.enabled();

        Timestamp now = Timestamp.from(clock.instant());
        db.update("""
                INSERT INTO agent_mcp_connector (
                    connector_id, tenant_id, owner_id, name, description, transport_type,
                    endpoint_or_command, enabled, status, timeout_ms, allowed_tools_json,
                    allowed_roles_json, allow_external_network, last_health_status,
                    last_health_message, synced_tools_json, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, account.tenant(), account.name(),
                req.name().trim(),
                req.description() == null ? "" : req.description().trim(),
                transport.name(), endpoint, enabled,
                enabled ? "UNVERIFIED" : "DISABLED",
                timeoutMs, writeJson(whitelist), writeJson(roles), allowExternal,
                null, "已创建，待执行连接测试与工具同步", writeJson(List.of()), now, now);

        if (enabled && transport == TransportType.MOCK_LOCAL) {
            testAndSync(account, id);
        }
        return getOwned(account, id);
    }

    ConnectorView toggleConnector(AgentSettings.Account account, String connectorId, boolean enabled) {
        ConnectorView existing = getOwned(account, connectorId);
        String nextStatus = enabled
                ? ("OK".equals(existing.lastHealthStatus()) ? "READY" : "UNVERIFIED")
                : "DISABLED";
        db.update("""
                UPDATE agent_mcp_connector SET enabled = ?, status = ?, updated_at = ?
                WHERE connector_id = ? AND tenant_id = ? AND owner_id = ?
                """, enabled, nextStatus, Timestamp.from(clock.instant()),
                connectorId, account.tenant(), account.name());
        return getOwned(account, connectorId);
    }

    void deleteConnector(AgentSettings.Account account, String connectorId) {
        ConnectorView existing = getOwned(account, connectorId);
        if (existing.builtin()) {
            throw new IllegalArgumentException("内置演示 MCP 连接器不可删除，可通过启停开关关闭");
        }
        db.update("DELETE FROM agent_mcp_connector WHERE connector_id = ? AND tenant_id = ? AND owner_id = ?",
                connectorId, account.tenant(), account.name());
    }

    /**
     * 健康检查与工具发现同步（内置失败隔离：单连接器异常仅标记 ERROR，绝不波及主系统）。
     */
    TestConnectorResult testAndSync(AgentSettings.Account account, String connectorId) {
        ConnectorView conn = getOwned(account, connectorId);
        long start = System.currentTimeMillis();
        try {
            validateSecurityPolicy(conn.transportType(), conn.endpointOrCommand(), conn.allowExternalNetwork());
            McpClient client = resolveClient(conn);
            List<SyncedToolSummary> allDiscovered = syncFromClient(conn.connectorId(), client, conn.allowedTools());
            int syncedCount = (int) allDiscovered.stream().filter(t -> t.readOnly() && t.whitelisted()).count();
            int blockedCount = allDiscovered.size() - syncedCount;
            long latency = System.currentTimeMillis() - start;
            String msg = "连接正常，已同步 " + syncedCount + " 个只读工具" + (blockedCount > 0 ? "，拦截/过滤 " + blockedCount + " 个工具" : "");
            updateHealth(account, conn.connectorId(), conn.enabled() ? "READY" : "DISABLED", "OK", msg, allDiscovered);
            return new TestConnectorResult(true, conn.enabled() ? "READY" : "DISABLED", latency, syncedCount, blockedCount, msg, allDiscovered);
        } catch (Exception ex) {
            long latency = System.currentTimeMillis() - start;
            String safeMsg = SecretCipher.redactText(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            updateHealth(account, conn.connectorId(), "ERROR", "FAILED", safeMsg, List.of());
            return new TestConnectorResult(false, "ERROR", latency, 0, 0, safeMsg, List.of());
        }
    }

    /**
     * 通过统一 ToolRegistry 安全校验 + McpToolAdapter 执行只读 MCP 工具，并写入调用审计。
     */
    InvokeToolResult invokeTool(AgentSettings.Account account, String connectorId,
                                String toolName, Map<String, Object> arguments) {
        long start = System.currentTimeMillis();
        ConnectorView conn = getOwned(account, connectorId);
        String registryId = registryToolId(connectorId, toolName);
        if (!conn.enabled()) {
            toolRegistry.recordAudit(account, null, registryId, SourceType.MCP, RiskLevel.L2,
                    "DENIED", 0, "MCP 连接器已停用：" + conn.name());
            return new InvokeToolResult(false, registryId, 0, List.of(), List.of(), null,
                    "MCP_CONNECTOR_DISABLED", "MCP 连接器已停用：" + conn.name());
        }
        if (!conn.allowedRoles().isEmpty() && !conn.allowedRoles().contains("ANALYST")) {
            toolRegistry.recordAudit(account, null, registryId, SourceType.MCP, RiskLevel.L2,
                    "DENIED", 0, "角色不匹配，已拒绝访问");
            return new InvokeToolResult(false, registryId, 0, List.of(), List.of(), null,
                    "MCP_ROLE_DENIED", "当前账号角色无权访问该 MCP 连接器");
        }
        if (!conn.allowedTools().isEmpty() && !conn.allowedTools().contains(toolName)) {
            toolRegistry.recordAudit(account, null, registryId, SourceType.MCP, RiskLevel.L2,
                    "DENIED", 0, "工具不在连接器白名单内：" + toolName);
            return new InvokeToolResult(false, registryId, 0, List.of(), List.of(), null,
                    "MCP_TOOL_NOT_WHITELISTED", "工具未在连接器白名单中：" + toolName);
        }

        List<ToolMetadata> mcpTools = asToolMetadata(account);
        var check = toolRegistry.validateInvocation(account, registryId, arguments, RiskLevel.L2, mcpTools);
        if (!check.valid()) {
            toolRegistry.recordAudit(account, null, registryId, SourceType.MCP,
                    check.tool() == null ? RiskLevel.L3 : check.tool().riskLevel(),
                    "DENIED", System.currentTimeMillis() - start, check.message());
            return new InvokeToolResult(false, registryId, System.currentTimeMillis() - start,
                    List.of(), List.of(), null, check.errorCode(), check.message());
        }

        try {
            McpClient client = resolveClient(conn);
            McpClient.McpToolDescriptor desc = client.listTools().stream()
                    .filter(d -> d.name().equals(toolName))
                    .findFirst()
                    .orElseThrow(() -> new NoSuchElementException("连接器未暴露该工具：" + toolName));
            McpToolAdapter adapter = new McpToolAdapter(client, desc);
            ExecutionContext execCtx = new ExecutionContext(
                    "mcp-" + UUID.randomUUID().toString().substring(0, 8),
                    account.tenant(), account.name(), "mcp-session", "general",
                    null, CancellationToken.none(), null, Map.of("connectorId", connectorId));
            ToolResult result = adapter.execute(execCtx, new ToolRequest(
                    adapter.definition().name(),
                    "MCP 只读工具调用：" + toolName,
                    arguments == null ? Map.of() : arguments));
            long latency = System.currentTimeMillis() - start;
            if (result.status() == ToolResult.Status.FAILED) {
                toolRegistry.recordAudit(account, null, registryId, SourceType.MCP, RiskLevel.L2,
                        "FAILED", latency, result.errorCode() + ": " + result.errorMessage());
                return new InvokeToolResult(false, registryId, latency, List.of(), List.of(), null,
                        result.errorCode(), result.errorMessage());
            }
            List<String> cols = result.data() == null ? List.of() : result.data().columns();
            List<List<Object>> rows = result.data() == null ? List.of() : result.data().rows();
            String summary = "已通过 MCP 连接器「" + conn.name() + "」返回 " + rows.size() + " 条只读记录";
            toolRegistry.recordAudit(account, null, registryId, SourceType.MCP, RiskLevel.L2,
                    "COMPLETED", latency, summary);
            return new InvokeToolResult(true, registryId, latency, cols, rows, summary, null, null);
        } catch (Exception ex) {
            long latency = System.currentTimeMillis() - start;
            String safeMsg = SecretCipher.redactText(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            toolRegistry.recordAudit(account, null, registryId, SourceType.MCP, RiskLevel.L2,
                    "FAILED", latency, safeMsg);
            return new InvokeToolResult(false, registryId, latency, List.of(), List.of(), null,
                    "MCP_EXEC_ERROR", "MCP 调用失败（已隔离）：" + safeMsg);
        }
    }

    /**
     * 将所有租户可见 MCP 连接器同步的工具转换为统一 ToolRegistry 元数据。
     */
    List<ToolMetadata> asToolMetadata(AgentSettings.Account account) {
        List<ToolMetadata> out = new ArrayList<>();
        for (ConnectorView conn : listConnectors(account)) {
            for (SyncedToolSummary t : conn.syncedTools()) {
                boolean allowed = conn.enabled() && t.readOnly() && t.whitelisted();
                out.add(new ToolMetadata(
                        t.registryToolId(),
                        conn.name() + " · " + t.toolName(),
                        t.description(),
                        t.inputSchema() == null ? Map.of() : t.inputSchema(),
                        SourceType.MCP,
                        conn.connectorId(),
                        t.readOnly() ? RiskLevel.L2 : RiskLevel.L3,
                        List.of("mcp:read", "mcp:" + conn.connectorId()),
                        conn.timeoutMs(),
                        t.readOnly(),
                        allowed,
                        t.readOnly() && t.whitelisted() && conn.enabled(),
                        null
                ));
            }
        }
        return out;
    }

    static String registryToolId(String connectorId, String toolName) {
        return "mcp." + connectorId + "." + toolName;
    }

    /**
     * MCP 安全防护校验：
     * - MOCK_LOCAL 仅允许 mock:// 前缀；
     * - HTTP_SSE 默认禁止外网请求（仅允许回环地址），永久禁止云元数据 IP、内嵌凭据、非 HTTP(S) 协议；
     * - STDIO 禁止 Shell 元字符与危险命令，默认仅允许受控本地二进制声明。
     */
    static void validateSecurityPolicy(TransportType transport, String endpointOrCommand, boolean allowExternalNetwork) {
        if (endpointOrCommand == null || endpointOrCommand.isBlank()) {
            throw new IllegalArgumentException("端点地址或命令不能为空");
        }
        switch (transport) {
            case MOCK_LOCAL -> {
                if (!endpointOrCommand.startsWith("mock://")) {
                    throw new IllegalArgumentException("本地模拟 MCP 必须使用 mock:// 前缀");
                }
            }
            case HTTP_SSE -> {
                URI uri;
                try {
                    uri = URI.create(endpointOrCommand);
                } catch (Exception ex) {
                    throw new IllegalArgumentException("无效的 HTTP/SSE 端点 URL");
                }
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
                if (!Set.of("http", "https").contains(scheme) || host.isBlank()) {
                    throw new IllegalArgumentException("MCP HTTP 端点仅支持合法的 http/https 地址");
                }
                if (uri.getUserInfo() != null) {
                    throw new IllegalArgumentException("MCP 端点禁止内嵌明文凭据");
                }
                if (host.equals("169.254.169.254") || host.endsWith(".internal") || host.equals("metadata.google.internal")) {
                    throw new IllegalArgumentException("安全策略禁止访问内部元数据服务地址");
                }
                boolean loopback = LOOPBACK_HOSTS.contains(host);
                if (!loopback && !allowExternalNetwork) {
                    throw new IllegalArgumentException("默认禁止未授权外网 MCP 请求，仅允许本机回环地址（localhost/127.0.0.1）");
                }
                if (!loopback && !"https".equals(scheme)) {
                    throw new IllegalArgumentException("授权外网 MCP 端点必须使用 HTTPS");
                }
            }
            case STDIO -> {
                if (DANGEROUS_SHELL_CHARS.matcher(endpointOrCommand).find()
                        || DANGEROUS_COMMANDS.matcher(endpointOrCommand).find()) {
                    throw new IllegalArgumentException("安全策略已拦截危险 STDIO 命令或 Shell 注入字符");
                }
                if (!endpointOrCommand.startsWith("mcp-safe://")) {
                    throw new IllegalArgumentException("当前版本 STDIO 传输默认禁止执行任意本机命令，请使用 MOCK_LOCAL 或本机回环 HTTP_SSE");
                }
            }
        }
    }

    private McpClient resolveClient(ConnectorView conn) {
        if (conn.transportType() == TransportType.MOCK_LOCAL) {
            boolean fail = conn.endpointOrCommand().contains("fail");
            String serverName = conn.endpointOrCommand().substring("mock://".length());
            return new LocalMockMcpClient(serverName, fail, 0L);
        }
        throw new IllegalStateException("传输协议 " + conn.transportType() + " 未检测到就绪的本地服务实例（请确认端点已启动或使用 MOCK_LOCAL 演示适配器）");
    }

    private List<SyncedToolSummary> syncFromClient(String connectorId, McpClient client, List<String> whitelist) {
        List<SyncedToolSummary> list = new ArrayList<>();
        for (McpClient.McpToolDescriptor d : client.listTools()) {
            boolean allowedByList = whitelist == null || whitelist.isEmpty() || whitelist.contains(d.name());
            list.add(new SyncedToolSummary(
                    d.name(),
                    registryToolId(connectorId, d.name()),
                    d.description(),
                    d.inputSchema(),
                    d.readOnly(),
                    allowedByList
            ));
        }
        return list;
    }

    private void updateHealth(AgentSettings.Account account, String connectorId,
                              String status, String healthStatus, String message,
                              List<SyncedToolSummary> tools) {
        String truncated = message == null ? "" : (message.length() > 500 ? message.substring(0, 500) : message);
        db.update("""
                UPDATE agent_mcp_connector
                SET status = ?, last_health_status = ?, last_health_message = ?,
                    synced_tools_json = ?, updated_at = ?
                WHERE connector_id = ? AND tenant_id = ? AND owner_id = ?
                """, status, healthStatus, truncated, writeJson(tools), Timestamp.from(clock.instant()),
                connectorId, account.tenant(), account.name());
    }

    private static TransportType parseTransport(String raw) {
        if (raw == null || raw.isBlank()) return TransportType.MOCK_LOCAL;
        try {
            return TransportType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("不支持的 MCP 传输类型：" + raw);
        }
    }

    private List<String> readStringList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return json.readValue(raw, new TypeReference<List<String>>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private List<SyncedToolSummary> readSyncedTools(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return json.readValue(raw, new TypeReference<List<SyncedToolSummary>>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String writeJson(Object obj) {
        try {
            return json.writeValueAsString(obj);
        } catch (Exception ex) {
            throw new IllegalStateException("MCP 配置序列化失败", ex);
        }
    }
}
