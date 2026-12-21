package io.dataanaagent.plugins.model;

import io.dataanaagent.spi.model.ModelProvider;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelResponse;
import io.dataanaagent.spi.model.ModelTaskType;
import io.dataanaagent.spi.model.ModelUsage;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

/**
 * Deterministic offline {@link ModelProvider} for zero-key quickstarts and reproducible unit/integration tests.
 * Supports both scripted per-task response queues and custom functional responders.
 */
public final class MockModelProvider implements ModelProvider {

    private final String providerId;
    private final Map<ModelTaskType, Deque<BiFunction<String, ModelRequest, String>>> scripted = new ConcurrentHashMap<>();
    private final BiFunction<String, ModelRequest, String> fallbackResponder;

    public MockModelProvider(String providerId, BiFunction<String, ModelRequest, String> fallbackResponder) {
        this.providerId = providerId == null ? "mock-provider" : providerId;
        this.fallbackResponder = fallbackResponder == null ? MockModelProvider::defaultRespond : fallbackResponder;
    }

    public MockModelProvider() {
        this("mock-provider", MockModelProvider::defaultRespond);
    }

    public MockModelProvider enqueue(ModelTaskType taskType, String... responses) {
        Deque<BiFunction<String, ModelRequest, String>> queue =
                scripted.computeIfAbsent(taskType, k -> new ArrayDeque<>());
        for (String r : responses) {
            queue.addLast((model, req) -> r);
        }
        return this;
    }

    public MockModelProvider enqueueHandler(ModelTaskType taskType, BiFunction<String, ModelRequest, String> handler) {
        scripted.computeIfAbsent(taskType, k -> new ArrayDeque<>()).addLast(handler);
        return this;
    }

    @Override
    public String providerId() {
        return providerId;
    }

    @Override
    public ModelResponse complete(String modelId, ModelRequest request) {
        Deque<BiFunction<String, ModelRequest, String>> queue = scripted.get(request.taskType());
        BiFunction<String, ModelRequest, String> fn = (queue != null && !queue.isEmpty()) ? queue.pollFirst() : null;
        String text = fn != null ? fn.apply(modelId, request) : fallbackResponder.apply(modelId, request);
        long inTok = Math.max(20L, (request.systemPrompt().length() + request.userPrompt().length()) / 4L);
        long outTok = Math.max(10L, text.length() / 4L);
        return new ModelResponse(text, modelId, new ModelUsage(inTok, outTok, 0L), "stop", 5L);
    }

    private static String defaultRespond(String modelId, ModelRequest req) {
        if (req.taskType() == ModelTaskType.VERIFY) {
            return "{\"status\":\"PASS\",\"issues\":[],\"remainingGoal\":\"\"}";
        }
        if (req.taskType() == ModelTaskType.SQL_REPAIR) {
            return "SELECT 1 LIMIT 1";
        }
        // Generic deterministic fallback for demo/testing if unscripted
        boolean hasEvidence = req.userPrompt().contains("evidenceCount: 1")
                || req.userPrompt().contains("evidenceCount: 2")
                || req.userPrompt().contains("evidenceCount: 3");
        if (hasEvidence) {
            return "{\"action\":\"FINISH\",\"summary\":\"Completed analysis based on collected verified evidence.\"}";
        }
        return "{\"action\":\"FINISH\",\"summary\":\"No additional tool call scripted in default MockModelProvider.\"}";
    }
}
