package io.dataanaagent.spi.model;

import io.dataanaagent.spi.control.CancellationToken;

/**
 * Normalized model invocation payload with optional cooperative {@link CancellationToken}.
 */
public record ModelRequest(
        ModelTaskType taskType,
        String systemPrompt,
        String userPrompt,
        int maxOutputTokens,
        DataClass dataClass,
        String effort,
        int timeoutMs,
        CancellationToken cancellationToken
) {
    public ModelRequest {
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        userPrompt = userPrompt == null ? "" : userPrompt;
        maxOutputTokens = maxOutputTokens <= 0 ? 2048 : maxOutputTokens;
        dataClass = dataClass == null ? DataClass.AGGREGATE : dataClass;
        timeoutMs = timeoutMs <= 0 ? 30_000 : timeoutMs;
        cancellationToken = cancellationToken == null ? CancellationToken.none() : cancellationToken;
    }

    public ModelRequest(ModelTaskType taskType,
                        String systemPrompt,
                        String userPrompt,
                        int maxOutputTokens,
                        DataClass dataClass,
                        String effort,
                        int timeoutMs) {
        this(taskType, systemPrompt, userPrompt, maxOutputTokens, dataClass, effort, timeoutMs, CancellationToken.none());
    }

    public long estimatedReservationTokens() {
        long chars = (long) systemPrompt.length() + userPrompt.length();
        return Math.max(64L, (chars / 3L) + 128L + maxOutputTokens);
    }
}
