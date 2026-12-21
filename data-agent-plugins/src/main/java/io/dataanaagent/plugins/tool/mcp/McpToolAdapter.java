package io.dataanaagent.plugins.tool.mcp;

import io.dataanaagent.spi.tool.AgentTool;
import io.dataanaagent.spi.tool.ExecutionContext;
import io.dataanaagent.spi.tool.TabularData;
import io.dataanaagent.spi.tool.ToolDefinition;
import io.dataanaagent.spi.tool.ToolRequest;
import io.dataanaagent.spi.tool.ToolResult;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Adapts a single read-only MCP tool descriptor exposed by an {@link McpClient}
 * into DataAnaAgent's {@link AgentTool} SPI.
 */
public final class McpToolAdapter implements AgentTool {

    private final McpClient client;
    private final McpClient.McpToolDescriptor descriptor;

    public McpToolAdapter(McpClient client, McpClient.McpToolDescriptor descriptor) {
        this.client = Objects.requireNonNull(client, "client");
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(
                "mcp." + descriptor.name(),
                descriptor.description(),
                descriptor.inputSchema(),
                Map.of("columns", "string[]", "rows", "any[][]"),
                descriptor.readOnly(),
                false,
                List.of("tool:mcp." + descriptor.name())
        );
    }

    @Override
    public ToolResult execute(ExecutionContext context, ToolRequest request) {
        context.cancellationToken().throwIfCancelled();
        if (!descriptor.readOnly()) {
            return ToolResult.failed("MCP_MUTATION_FORBIDDEN", "Only read-only MCP tools may be invoked by the analysis engine");
        }
        Map<String, String> callerCtx = Map.of(
                "tenantId", context.tenantId(),
                "ownerId", context.ownerId(),
                "domainId", context.domainId(),
                "runId", context.runId()
        );
        McpClient.McpCallResponse resp = client.callTool(descriptor.name(), request.arguments(), callerCtx);
        if (!resp.success()) {
            return ToolResult.failed(
                    resp.errorCode() == null ? "MCP_CALL_FAILED" : resp.errorCode(),
                    resp.errorMessage() == null ? "MCP tool call failed" : resp.errorMessage()
            );
        }
        List<String> cols = (resp.columns() == null || resp.columns().isEmpty())
                ? List.of("content") : resp.columns();
        List<List<Object>> rows = (resp.rows() == null || resp.rows().isEmpty())
                ? (resp.textContent() == null ? List.of() : List.of(List.of(resp.textContent())))
                : resp.rows();
        TabularData data = new TabularData(cols, rows, null, "mcp", "", false, Map.of("mcpTool", descriptor.name()));
        String title = request.purpose() != null ? request.purpose() : descriptor.name();
        return rows.isEmpty() ? ToolResult.empty(title, data) : ToolResult.ready(title, data);
    }
}
