package io.dataanaagent.spi.model;

/**
 * Token usage accounting returned by a model provider.
 */
public record ModelUsage(
        Long inputTokens,
        Long outputTokens,
        Long cachedTokens
) {
    public long totalTokensOrZero() {
        return (inputTokens == null ? 0L : inputTokens) + (outputTokens == null ? 0L : outputTokens);
    }
}
