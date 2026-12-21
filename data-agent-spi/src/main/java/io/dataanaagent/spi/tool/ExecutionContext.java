package io.dataanaagent.spi.tool;

import io.dataanaagent.spi.control.BudgetSnapshot;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.domain.DomainContext;

import java.util.Map;

/**
 * Immutable execution context propagated into tool invocations.
 */
public record ExecutionContext(
        String runId,
        String tenantId,
        String ownerId,
        String sessionId,
        String domainId,
        DomainContext domainContext,
        CancellationToken cancellationToken,
        BudgetSnapshot budgetSnapshot,
        Map<String, Object> attributes
) {
    public ExecutionContext {
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }
}
