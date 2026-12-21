package io.dataanaagent.spi.tool;

import java.util.Map;

/**
 * Structured outcome returned by synchronous or asynchronous tools.
 */
public record ToolResult(
        Status status,
        String title,
        TabularData data,
        String remoteTicketId,
        long suggestedPollIntervalMs,
        String errorCode,
        String errorMessage,
        Map<String, Object> metadata
) {
    public enum Status {
        READY,
        PENDING,
        EMPTY,
        FAILED
    }

    public ToolResult {
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public static ToolResult ready(String title, TabularData data) {
        return new ToolResult(Status.READY, title, data, null, 0L, null, null, Map.of());
    }

    public static ToolResult empty(String title, TabularData data) {
        return new ToolResult(Status.EMPTY, title, data, null, 0L, null, null, Map.of());
    }

    public static ToolResult pending(String title, String remoteTicketId, long suggestedPollIntervalMs, Map<String, Object> metadata) {
        return new ToolResult(Status.PENDING, title, null, remoteTicketId, Math.max(100L, suggestedPollIntervalMs), null, null, metadata);
    }

    public static ToolResult failed(String errorCode, String errorMessage) {
        return new ToolResult(Status.FAILED, null, null, null, 0L, errorCode, errorMessage, Map.of());
    }
}
