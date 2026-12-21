package io.dataanaagent.spi.tool;

import java.util.Map;

/**
 * Validated invocation request passed to an {@link AgentTool}.
 */
public record ToolRequest(
        String toolName,
        String purpose,
        Map<String, Object> arguments
) {
    public ToolRequest {
        arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
    }

    public String stringArg(String key) {
        Object val = arguments.get(key);
        return val == null ? null : String.valueOf(val);
    }
}
