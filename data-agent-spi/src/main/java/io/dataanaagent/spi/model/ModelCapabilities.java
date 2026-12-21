package io.dataanaagent.spi.model;

import java.math.BigDecimal;
import java.util.Set;

/**
 * Capability and governance metadata for a configured model endpoint.
 */
public record ModelCapabilities(
        String alias,
        String modelId,
        int maxContextTokens,
        int maxOutputTokens,
        boolean supportsStreaming,
        boolean supportsStructuredOutput,
        Set<String> supportedEfforts,
        Set<DataClass> allowedDataClasses,
        int maxConcurrency,
        int timeoutMs,
        BigDecimal inputPricePerMillionUsd,
        BigDecimal outputPricePerMillionUsd,
        BigDecimal cachedPricePerMillionUsd
) {
    public ModelCapabilities {
        supportedEfforts = supportedEfforts == null ? Set.of() : Set.copyOf(supportedEfforts);
        allowedDataClasses = allowedDataClasses == null ? Set.of(DataClass.SYNTHETIC) : Set.copyOf(allowedDataClasses);
        maxConcurrency = Math.max(1, maxConcurrency);
        timeoutMs = Math.max(1000, timeoutMs);
    }
}
