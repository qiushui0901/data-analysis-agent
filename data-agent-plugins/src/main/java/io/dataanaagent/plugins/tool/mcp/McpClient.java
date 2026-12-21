package io.dataanaagent.plugins.tool.mcp;

import java.util.List;
import java.util.Map;

/**
 * Vendor-agnostic Model Context Protocol (MCP) client SPI for plugging external MCP servers
 * into DataAnaAgent without coupling to any proprietary transport or authentication scheme.
 */
public interface McpClient {

    record McpToolDescriptor(
            String name,
            String description,
            Map<String, Object> inputSchema,
            boolean readOnly
    ) {}

    record McpCallResponse(
            boolean success,
            List<String> columns,
            List<List<Object>> rows,
            String textContent,
            String errorCode,
            String errorMessage
    ) {}

    List<McpToolDescriptor> listTools();

    McpCallResponse callTool(String toolName, Map<String, Object> arguments, Map<String, String> callerContext);
}
