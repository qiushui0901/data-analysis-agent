package io.dataanaagent.core.model;

import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.storage.ModelCallAuditRecord;

/**
 * Per-call context passed into {@link ModelRouter}.
 */
public record ModelCallContext(
        String runId,
        int decisionNo,
        int callNo,
        String policyVersion,
        String promptVersion,
        BudgetLedger budget,
        String excludedModelId,
        CancellationToken cancellationToken,
        ModelCallObserver observer
) {
    public ModelCallContext {
        cancellationToken = cancellationToken == null ? CancellationToken.none() : cancellationToken;
    }

    public interface ModelCallObserver {
        void onAttempt(ModelCallAuditRecord record);
    }
}
