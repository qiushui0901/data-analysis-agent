package io.dataanaagent.spi.model;

/**
 * Normalized output returned from a {@link ModelProvider}.
 */
public record ModelResponse(
        String text,
        String modelId,
        ModelUsage usage,
        String finishReason,
        long latencyMs
) {
}
