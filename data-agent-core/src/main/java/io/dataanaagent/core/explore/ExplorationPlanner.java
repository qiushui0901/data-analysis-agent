package io.dataanaagent.core.explore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.core.evidence.EvidenceItem;
import io.dataanaagent.core.evidence.ResultReviewer;
import io.dataanaagent.core.model.BudgetLedger;
import io.dataanaagent.core.model.ModelCallContext;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.core.prompt.PromptAssembler;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.domain.DomainContext;
import io.dataanaagent.spi.model.DataClass;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelResponse;
import io.dataanaagent.spi.model.ModelTaskType;
import io.dataanaagent.spi.tool.ToolDefinition;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Dynamic complexity-aware exploration planner:
 * - Classifies question complexity to select task tier & effort;
 * - Uses {@link PromptAssembler} to compose modular prompts;
 * - Parses strict JSON decisions with at most ONE {@code correctOnce} format repair.
 */
public final class ExplorationPlanner {

    private static final ObjectMapper JSON = new ObjectMapper();

    public enum Complexity {
        SIMPLE,
        STANDARD,
        COMPLEX
    }

    public record Decision(
            String action,
            String toolName,
            String purpose,
            Map<String, Object> arguments,
            String parallelSyncTool,
            Map<String, Object> parallelSyncArgs,
            String templateId,
            Map<String, String> templateParams,
            List<String> plan,
            String summary,
            String missing,
            String question,
            String modelId,
            Complexity complexity,
            String hypothesis,
            String planChangeReason,
            List<String> recommendations
    ) {
        public Decision {
            arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
            parallelSyncArgs = parallelSyncArgs == null ? Map.of() : Map.copyOf(parallelSyncArgs);
            templateParams = templateParams == null ? Map.of() : Map.copyOf(templateParams);
            plan = plan == null ? List.of() : List.copyOf(plan);
            recommendations = recommendations == null ? List.of() : List.copyOf(recommendations);
        }

        public Decision(
                String action,
                String toolName,
                String purpose,
                Map<String, Object> arguments,
                String parallelSyncTool,
                Map<String, Object> parallelSyncArgs,
                String templateId,
                Map<String, String> templateParams,
                List<String> plan,
                String summary,
                String missing,
                String question,
                String modelId,
                Complexity complexity
        ) {
            this(action, toolName, purpose, arguments, parallelSyncTool, parallelSyncArgs,
                    templateId, templateParams, plan, summary, missing, question, modelId, complexity,
                    null, null, List.of());
        }
    }

    private final ModelRouter modelRouter;
    private final PromptAssembler promptAssembler;

    public ExplorationPlanner(ModelRouter modelRouter, PromptAssembler promptAssembler) {
        this.modelRouter = modelRouter;
        this.promptAssembler = promptAssembler == null ? new PromptAssembler() : promptAssembler;
    }

    public String policyVersion() {
        return modelRouter.policyVersion();
    }

    public Complexity classifyComplexity(ExplorationState state) {
        String q = state.originalQuestion == null ? "" : state.originalQuestion.toLowerCase();
        if (q.matches("(?s).*(why|root cause|attribut|correlat|cohort|churn|retention|为什么|原因|归因|拆解|流失|留存|对比).*")
                || state.turns > 2) {
            return Complexity.COMPLEX;
        }
        if (q.length() < 40 && state.evidence.isEmpty() && !q.contains(" and ") && !q.contains("同时")) {
            return Complexity.SIMPLE;
        }
        return Complexity.STANDARD;
    }

    public Decision nextDecision(String runId,
                                 DomainContext domainContext,
                                 ExplorationState state,
                                 Collection<ToolDefinition> tools,
                                 List<String> verifiedExperiences,
                                 BudgetLedger budget,
                                 CancellationToken cancellationToken,
                                 ModelCallContext.ModelCallObserver observer) {
        return nextDecision(runId, domainContext, state, tools, verifiedExperiences, budget, cancellationToken, observer, null);
    }

    public Decision nextDecision(String runId,
                                 DomainContext domainContext,
                                 ExplorationState state,
                                 Collection<ToolDefinition> tools,
                                 List<String> verifiedExperiences,
                                 BudgetLedger budget,
                                 CancellationToken cancellationToken,
                                 ModelCallContext.ModelCallObserver observer,
                                 java.util.function.Consumer<String> streamChunkSink) {
        Complexity complexity = classifyComplexity(state);
        ModelTaskType taskType = state.turns <= 1
                ? (complexity == Complexity.COMPLEX ? ModelTaskType.ROOT_CAUSE_ANALYSIS : ModelTaskType.PLAN)
                : ModelTaskType.REPLAN;

        Map<String, Object> runtimeCtx = new LinkedHashMap<>();
        runtimeCtx.put("turn", state.turns);
        runtimeCtx.put("complexity", complexity.name());
        runtimeCtx.put("evidenceCount", state.evidence.size());
        if (state.priorQuestion != null && !state.priorQuestion.isBlank()) {
            runtimeCtx.put("priorTurnQuestion", state.priorQuestion);
        }
        if (state.currentHypothesis != null && !state.currentHypothesis.isBlank()) {
            runtimeCtx.put("currentHypothesis", state.currentHypothesis);
        }
        if (state.clarifiedNote != null && !state.clarifiedNote.isBlank()) {
            runtimeCtx.put("userClarification", state.clarifiedNote);
        }
        if (state.activeFilters != null && !state.activeFilters.isEmpty()) {
            runtimeCtx.put("activeFilters", state.activeFilters);
        }
        if (state.remainingGoal != null && !state.remainingGoal.isBlank()) {
            runtimeCtx.put("remainingGoal", state.remainingGoal);
        }
        if (!state.evidence.isEmpty()) {
            List<String> summaries = new ArrayList<>();
            for (EvidenceItem e : state.evidence) {
                StringBuilder sb = new StringBuilder();
                sb.append(e.id()).append("(").append(e.toolName())
                        .append(", rows=").append(e.rowCount())
                        .append(", title=").append(e.title()).append(")");
                if (e.data() != null && !e.data().columns().isEmpty() && !e.data().rows().isEmpty()) {
                    sb.append(" cols=").append(e.data().columns());
                    int maxPreview = Math.min(6, e.data().rows().size());
                    sb.append(" sample=").append(e.data().rows().subList(0, maxPreview));
                }
                summaries.add(sb.toString());
            }
            runtimeCtx.put("collectedEvidence", summaries);
        }
        if (!state.queryTemplates.isEmpty()) {
            runtimeCtx.put("availableTemplates", state.queryTemplates.keySet());
        }

        PromptAssembler.AssembledPrompt assembled = promptAssembler.assemble(new PromptAssembler.AssemblyRequest(
                "planner.md",
                tools,
                false,
                domainContext,
                runtimeCtx,
                verifiedExperiences,
                state.originalQuestion
        ));

        ModelCallContext callCtx = new ModelCallContext(
                runId, state.turns, 1, modelRouter.policyVersionForRun(runId), assembled.promptVersion(),
                budget, null, cancellationToken, observer
        );
        String effort = switch (complexity) {
            case SIMPLE -> "low";
            case STANDARD -> "medium";
            case COMPLEX -> "high";
        };
        ModelRequest req = new ModelRequest(taskType, assembled.systemPrompt(), assembled.userPrompt(),
                2048, DataClass.AGGREGATE, effort, 30_000);
        ModelResponse resp;
        if (streamChunkSink != null) {
            try {
                resp = modelRouter.stream(taskType, callCtx, req, streamChunkSink);
            } catch (IllegalStateException noStreamingCandidate) {
                // Gracefully fall back to non-streaming when routed model disables streaming
                resp = modelRouter.complete(taskType, callCtx, req);
            }
        } else {
            resp = modelRouter.complete(taskType, callCtx, req);
        }
        Decision parsed = tryParse(resp.text(), resp.modelId(), complexity);
        if (parsed != null) {
            return parsed;
        }

        // Single format correction attempt
        ModelCallContext fixCtx = new ModelCallContext(
                runId, state.turns, 2, modelRouter.policyVersionForRun(runId), assembled.promptVersion(),
                budget, null, cancellationToken, observer
        );
        ModelRequest fixReq = new ModelRequest(
                taskType,
                assembled.systemPrompt(),
                "Your previous response was not valid JSON. Return ONLY a JSON object with keys: "
                        + "action (CALL_TOOL|CLARIFY|FINISH), tool, purpose, args, plan, summary, missing, question.",
                1024, DataClass.AGGREGATE, "low", 20_000
        );
        ModelResponse fixed = modelRouter.correctOnce(taskType, fixCtx, fixReq);
        return tryParse(fixed.text(), fixed.modelId(), complexity);
    }

    @SuppressWarnings("unchecked")
    static Decision tryParse(String rawText, String modelId, Complexity complexity) {
        String json = ResultReviewer.extractJsonObject(rawText);
        if (json == null) return null;
        try {
            JsonNode root = JSON.readTree(json);
            String action = root.path("action").asText("").trim().toUpperCase();
            if (!List.of("CALL_TOOL", "CLARIFY", "FINISH").contains(action)) {
                return null;
            }
            String tool = blankToNull(root.path("tool").asText(null));
            String purpose = blankToNull(root.path("purpose").asText(null));
            Map<String, Object> args = root.path("args").isObject()
                    ? JSON.convertValue(root.path("args"), Map.class) : Map.of();

            String parallelTool = null;
            Map<String, Object> parallelArgs = Map.of();
            if (root.path("parallelSync").isObject()) {
                JsonNode p = root.path("parallelSync");
                parallelTool = blankToNull(p.path("tool").asText(null));
                if (p.path("args").isObject()) {
                    parallelArgs = JSON.convertValue(p.path("args"), Map.class);
                }
            }

            String templateId = blankToNull(root.path("templateId").asText(null));
            Map<String, String> templateParams = new LinkedHashMap<>();
            if (root.path("templateParams").isObject()) {
                root.path("templateParams").fields().forEachRemaining(e -> templateParams.put(e.getKey(), e.getValue().asText("")));
            }

            List<String> plan = new ArrayList<>();
            if (root.path("plan").isArray()) {
                for (JsonNode n : root.path("plan")) {
                    if (!n.asText("").isBlank()) plan.add(n.asText());
                }
            }
            List<String> recommendations = new ArrayList<>();
            if (root.path("recommendations").isArray()) {
                for (JsonNode n : root.path("recommendations")) {
                    if (!n.asText("").isBlank()) recommendations.add(n.asText().trim());
                }
            }
            return new Decision(
                    action,
                    tool,
                    purpose,
                    args,
                    parallelTool,
                    parallelArgs,
                    templateId,
                    templateParams,
                    plan,
                    blankToNull(root.path("summary").asText(null)),
                    blankToNull(root.path("missing").asText(null)),
                    blankToNull(root.path("question").asText(null)),
                    modelId,
                    complexity,
                    blankToNull(root.path("hypothesis").asText(null)),
                    blankToNull(root.path("planChangeReason").asText(null)),
                    recommendations
            );
        } catch (Exception ex) {
            return null;
        }
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }
}
