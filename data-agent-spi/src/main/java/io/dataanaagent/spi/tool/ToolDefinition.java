package io.dataanaagent.spi.tool;

import java.util.List;
import java.util.Map;

/**
 * Metadata contract for a tool exposed to the autonomous analysis engine.
 */
public record ToolDefinition(
        String name,
        String description,
        Map<String, Object> inputSchema,
        Map<String, Object> outputSchema,
        boolean readOnly,
        boolean async,
        List<String> requiredPermissions
) {
    public ToolDefinition {
        inputSchema = inputSchema == null ? Map.of() : Map.copyOf(inputSchema);
        outputSchema = outputSchema == null ? Map.of() : Map.copyOf(outputSchema);
        requiredPermissions = requiredPermissions == null ? List.of() : List.copyOf(requiredPermissions);
    }
}
