package io.dataanaagent.core.evidence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.core.model.ModelCallContext;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.core.prompt.PromptAssembler;
import io.dataanaagent.spi.domain.DomainContext;
import io.dataanaagent.spi.model.DataClass;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelResponse;
import io.dataanaagent.spi.model.ModelTaskType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cross-model consistency reviewer:
 * Explicitly excludes the original planning model ID via {@link ModelTaskType#VERIFY}
 * and returns a structured {@link ReviewStatus} ({@code PASS}, {@code NEED_CLARIFY}, {@code FAIL}).
 */
public final class ResultReviewer {

    private static final ObjectMapper JSON = new ObjectMapper();

    public enum ReviewStatus {
        PASS,
        NEED_CLARIFY,
        FAIL
    }

    public record ReviewOutcome(
            ReviewStatus status,
            List<String> issues,
            String remainingGoal,
            String clarifyMissing,
            String clarifyQuestion,
            String reviewerModelId
    ) {
        public ReviewOutcome {
            issues = issues == null ? List.of() : List.copyOf(issues);
        }
    }

    private final ModelRouter modelRouter;
    private final PromptAssembler promptAssembler;

    public ResultReviewer(ModelRouter modelRouter, PromptAssembler promptAssembler) {
        this.modelRouter = modelRouter;
        this.promptAssembler = promptAssembler == null ? new PromptAssembler() : promptAssembler;
    }

    public ReviewOutcome review(DomainContext domainContext,
                                String question,
                                String proposedTool,
                                String proposedSql,
                                String purpose,
                                List<EvidenceItem> priorEvidence,
                                ModelCallContext verifyCtx) {
        if (modelRouter == null) {
            return new ReviewOutcome(ReviewStatus.PASS, List.of(), null, null, null, null);
        }
        if (verifyCtx == null || verifyCtx.excludedModelId() == null || verifyCtx.excludedModelId().isBlank()) {
            throw new IllegalArgumentException("Cross-model review requires excludedModelId of the original model");
        }
        Map<String, Object> runtimeCtx = new LinkedHashMap<>();
        runtimeCtx.put("proposedTool", proposedTool);
        runtimeCtx.put("purpose", purpose == null ? "" : purpose);
        if (proposedSql != null) runtimeCtx.put("proposedSql", proposedSql);
        runtimeCtx.put("priorEvidenceCount", priorEvidence == null ? 0 : priorEvidence.size());

        PromptAssembler.AssembledPrompt prompt = promptAssembler.assemble(new PromptAssembler.AssemblyRequest(
                "reviewer.md",
                List.of(),
                false,
                domainContext,
                runtimeCtx,
                List.of(),
                question
        ));

        ModelResponse response = modelRouter.complete(
                ModelTaskType.VERIFY,
                verifyCtx,
                new ModelRequest(ModelTaskType.VERIFY, prompt.systemPrompt(), prompt.userPrompt(),
                        1024, DataClass.AGGREGATE, null, 30_000)
        );
        return parseOutcome(response.text(), response.modelId());
    }

    static ReviewOutcome parseOutcome(String rawText, String reviewerModelId) {
        String json = extractJsonObject(rawText);
        if (json == null) {
            return new ReviewOutcome(ReviewStatus.FAIL, List.of("Reviewer returned non-JSON output"), null, null, null, reviewerModelId);
        }
        try {
            JsonNode node = JSON.readTree(json);
            String rawStatus = node.path("status").asText("FAIL").trim().toUpperCase();
            ReviewStatus status = switch (rawStatus) {
                case "PASS" -> ReviewStatus.PASS;
                case "NEED_CLARIFY" -> ReviewStatus.NEED_CLARIFY;
                default -> ReviewStatus.FAIL;
            };
            List<String> issues = new ArrayList<>();
            if (node.path("issues").isArray()) {
                for (JsonNode n : node.path("issues")) {
                    if (!n.asText("").isBlank()) issues.add(n.asText());
                }
            }
            String remaining = blankToNull(node.path("remainingGoal").asText(null));
            String missing = blankToNull(node.path("missing").asText(null));
            String clarifyQ = blankToNull(node.path("question").asText(null));
            if (status == ReviewStatus.PASS && !issues.isEmpty()) {
                status = ReviewStatus.FAIL;
            }
            return new ReviewOutcome(status, issues, remaining, missing, clarifyQ, reviewerModelId);
        } catch (Exception ex) {
            return new ReviewOutcome(ReviewStatus.FAIL, List.of("Failed to parse reviewer JSON: " + ex.getMessage()), null, null, null, reviewerModelId);
        }
    }

    public static String extractJsonObject(String raw) {
        if (raw == null) return null;
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        return raw.substring(start, end + 1);
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }
}
