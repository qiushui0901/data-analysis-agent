package io.dataanaagent.core.explore;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.dataanaagent.core.evidence.EvidenceItem;
import io.dataanaagent.core.sql.QueryTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mutable run-scoped state tracked across exploration turns, async waits, and user clarifications.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class ExplorationState {
    public String tenantId;
    public String domainId;
    public String originalQuestion;
    public String priorQuestion;
    public String clarifiedNote;
    public String currentHypothesis;
    public Map<String, String> activeFilters = new LinkedHashMap<>();
    public List<String> confirmedMetrics = new ArrayList<>();
    public List<String> recommendations = new ArrayList<>();
    public String status = "QUEUED";
    public String stopReason;
    public int turns;
    public int maxTurns = 8;
    public int toolExecutions;
    public int maxToolExecutions = 6;
    public int remoteSubmissions;
    public int maxRemoteSubmissions = 2;
    public String draftSummary;
    public String lastPlanningModelId;
    public String remainingGoal;

    public String pendingQuestionId;
    public String clarifyMissing;
    public String clarifyQuestion;
    public Instant waitingUserSince;

    // Pending async tool tracking
    public String pendingAsyncTool;
    public String pendingAsyncTicketId;
    public int pendingAsyncStepNo;
    public String pendingAsyncPurpose;
    public String pendingAsyncSql;

    // Optional independent synchronous tool scheduled to run alongside an in-flight async tool
    public String parallelSyncTool;
    public Map<String, Object> parallelSyncArgs = new LinkedHashMap<>();
    public String parallelSyncPurpose;

    public List<String> pendingPlan = new ArrayList<>();
    public List<EvidenceItem> evidence = new ArrayList<>();
    @JsonIgnore
    public Map<String, QueryTemplate> queryTemplates = new LinkedHashMap<>();
    public List<String> assumptions = new ArrayList<>();
    public List<String> dataGaps = new ArrayList<>();
    public List<String> trace = new ArrayList<>();

    public String nextEvidenceId() {
        return "E" + (evidence.size() + 1);
    }

    public void addEvidence(EvidenceItem item) {
        addEvidence(item, java.util.Set.of());
    }

    public void addEvidence(EvidenceItem item, java.util.Set<String> protectedColumns) {
        evidence.add(item);
        if (item.data() != null && item.data().sql() != null && !item.truncated() && item.rowCount() > 0) {
            QueryTemplate.extract(item.id(), item.toolName(), tenantId, domainId, item.data().sql(), protectedColumns)
                    .ifPresent(tpl -> queryTemplates.put(item.id(), tpl));
        }
    }

    @JsonIgnore
    public boolean isTerminal() {
        return "COMPLETED".equals(status) || "PARTIAL".equals(status)
                || "FAILED".equals(status) || "CANCELLED".equals(status);
    }

    public void rebuildTemplatesFromEvidence(java.util.Set<String> protectedColumns) {
        queryTemplates.clear();
        for (EvidenceItem item : evidence) {
            if (item.data() != null && item.data().sql() != null && !item.truncated() && item.rowCount() > 0) {
                QueryTemplate.extract(item.id(), item.toolName(), tenantId, domainId, item.data().sql(), protectedColumns)
                        .ifPresent(tpl -> queryTemplates.put(item.id(), tpl));
            }
        }
    }
}
