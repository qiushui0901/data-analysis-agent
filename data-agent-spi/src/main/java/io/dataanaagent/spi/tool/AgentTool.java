package io.dataanaagent.spi.tool;

/**
 * Extension point for synchronous and asynchronous analytical data tools.
 */
public interface AgentTool {
    ToolDefinition definition();

    ToolResult execute(ExecutionContext context, ToolRequest request);

    default boolean isAsync() {
        return definition().async();
    }

    default ToolResult poll(ExecutionContext context, String remoteTicketId) {
        throw new UnsupportedOperationException("Tool " + definition().name() + " does not support async polling");
    }

    default boolean cancel(ExecutionContext context, String remoteTicketId) {
        return false;
    }
}
