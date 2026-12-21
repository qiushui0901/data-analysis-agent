package io.dataanaagent.plugins.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.model.ModelException;
import io.dataanaagent.spi.model.ModelProvider;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelResponse;
import io.dataanaagent.spi.model.ModelUsage;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Lightweight JDK-17 {@link HttpClient} adapter for any OpenAI-compatible Chat Completions endpoint.
 * Security & cancellation invariants:
 * - Zero hardcoded URLs or credentials (strictly injected via {@link Config} or environment variables);
 * - Uses {@code sendAsync} with cooperative {@link CancellationToken} propagation so in-flight HTTP calls
 *   are actively cancelled when a run is cancelled;
 * - Properly restores thread interrupt status on {@link InterruptedException} and throws non-retryable
 *   {@code MODEL_INTERRUPTED} so {@code ModelRouter} never retries an interrupted call.
 */
public final class OpenAiCompatibleModelProvider implements ModelProvider {

    private static final ObjectMapper JSON = new ObjectMapper();

    public record Config(
            String providerId,
            String baseUrl,
            String apiKey,
            Duration connectTimeout
    ) {
        public Config {
            providerId = (providerId == null || providerId.isBlank()) ? "openai-compatible" : providerId;
            connectTimeout = connectTimeout == null ? Duration.ofSeconds(10) : connectTimeout;
        }

        @Override public String toString() { return "Config[provider=" + providerId + "]"; }

        public static Config fromEnvironment() {
            String baseUrl = System.getenv("DATA_AGENT_API_BASE_URL");
            String apiKey = System.getenv("DATA_AGENT_API_KEY");
            if (baseUrl == null || baseUrl.isBlank()) {
                throw new IllegalStateException("Environment variable DATA_AGENT_API_BASE_URL is not set");
            }
            if (apiKey == null || apiKey.isBlank()) {
                throw new IllegalStateException("Environment variable DATA_AGENT_API_KEY is not set");
            }
            return new Config("openai-compatible", baseUrl.trim(), apiKey.trim(), Duration.ofSeconds(10));
        }
    }

    private final Config config;
    private final HttpClient httpClient;

    private final boolean sendEffort;

    public OpenAiCompatibleModelProvider(Config config) {
        this(config, true);
    }

    public OpenAiCompatibleModelProvider(Config config, boolean sendEffort) {
        this.sendEffort = sendEffort;
        this.config = Objects.requireNonNull(config, "config");
        if (config.baseUrl() == null || config.baseUrl().isBlank()) {
            throw new IllegalArgumentException("baseUrl is required");
        }
        if (config.apiKey() == null || config.apiKey().isBlank()) {
            throw new IllegalArgumentException("apiKey is required");
        }
        URI endpoint = URI.create(config.baseUrl());
        if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getQuery() != null
                || endpoint.getFragment() != null || !("https".equals(endpoint.getScheme())
                || ("http".equals(endpoint.getScheme()) && java.util.Set.of("localhost","127.0.0.1","[::1]").contains(endpoint.getHost()))))
            throw new IllegalArgumentException("Use HTTPS or loopback HTTP for the model base URL");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .build();
    }

    @Override
    public String providerId() {
        return config.providerId();
    }

    @Override
    public ModelResponse complete(String modelId, ModelRequest request) {
        CancellationToken cancelToken = request.cancellationToken() == null
                ? CancellationToken.none() : request.cancellationToken();
        if (cancelToken.isCancelled()) {
            throw new ModelException("MODEL_CANCELLED", "Model request cancelled before dispatch", false);
        }
        long start = System.currentTimeMillis();
        CompletableFuture<HttpResponse<String>> future = null;
        try {
            ObjectNode payload = JSON.createObjectNode();
            payload.put("model", modelId);
            payload.put("max_tokens", request.maxOutputTokens());
            if (sendEffort && request.effort() != null && !request.effort().isBlank()) {
                payload.put("reasoning_effort", request.effort());
            }
            ArrayNode messages = payload.putArray("messages");
            if (!request.systemPrompt().isBlank()) {
                messages.addObject().put("role", "system").put("content", request.systemPrompt());
            }
            messages.addObject().put("role", "user").put("content", request.userPrompt());

            String endpoint = config.baseUrl().endsWith("/")
                    ? config.baseUrl() + "chat/completions"
                    : config.baseUrl() + "/chat/completions";

            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMillis(request.timeoutMs()))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + config.apiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)))
                    .build();

            future = httpClient.sendAsync(httpReq, HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> resp = awaitWithCancellation(future, request.timeoutMs(), cancelToken);
            long latency = System.currentTimeMillis() - start;
            int status = resp.statusCode();

            if (status == 401 || status == 403) {
                throw new ModelException("MODEL_AUTH_ERROR", "模型认证失败，请检查凭据 (HTTP " + status + ")", false);
            }
            if (status == 408 || status == 429 || status >= 500) {
                throw new ModelException("MODEL_UPSTREAM_RETRYABLE", "模型暂时不可用，请稍后重试 (HTTP " + status + ")", true);
            }
            if (status < 200 || status >= 300) {
                throw new ModelException("MODEL_BAD_REQUEST", "模型拒绝请求，请检查模型名称和参数 (HTTP " + status + ")", false);
            }

            JsonNode root = JSON.readTree(resp.body());
            JsonNode choice = root.path("choices").path(0);
            JsonNode content = choice.path("message").path("content");
            StringBuilder parts = new StringBuilder();
            if (content.isTextual()) parts.append(content.textValue());
            if (content.isArray()) for (JsonNode part : content) {
                if ("text".equals(part.path("type").asText())) parts.append(part.path("text").asText(""));
            }
            String text = parts.toString();
            if ("length".equals(choice.path("finish_reason").asText()))
                throw new ModelException("MODEL_TRUNCATED", "模型输出超出长度限制，请缩小问题范围", false);
            if (text.isBlank()) throw new ModelException("MODEL_INVALID_RESPONSE", "模型响应缺少文本内容", false);
            String finishReason = choice.path("finish_reason").asText("stop");
            String resolvedModel = root.path("model").asText(modelId);
            JsonNode usageNode = root.path("usage");
            ModelUsage usage = usageNode.isObject()
                    ? new ModelUsage(
                    usageNode.has("prompt_tokens") ? usageNode.get("prompt_tokens").asLong() : null,
                    usageNode.has("completion_tokens") ? usageNode.get("completion_tokens").asLong() : null,
                    usageNode.path("prompt_tokens_details").has("cached_tokens")
                            ? usageNode.path("prompt_tokens_details").get("cached_tokens").asLong() : null)
                    : null;
            return new ModelResponse(text, resolvedModel, usage, finishReason, latency);
        } catch (InterruptedException ie) {
            if (future != null) future.cancel(true);
            Thread.currentThread().interrupt();
            throw new ModelException("MODEL_INTERRUPTED", "Model HTTP call interrupted", false, ie);
        } catch (ModelException me) {
            throw me;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new ModelException("MODEL_INVALID_RESPONSE", "模型响应不是有效 JSON", false);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() == null ? ee : ee.getCause();
            if (cause instanceof java.net.http.HttpTimeoutException)
                throw new ModelException("MODEL_TIMEOUT", "模型请求超时，请稍后重试", true);
            throw new ModelException("MODEL_NETWORK_ERROR", "无法连接模型服务，请检查地址和网络", true);
        } catch (Exception ex) {
            throw new ModelException("MODEL_NETWORK_ERROR", "模型调用失败，请检查配置", true);
        }
    }

    private static HttpResponse<String> awaitWithCancellation(CompletableFuture<HttpResponse<String>> future,
                                                              int timeoutMs,
                                                              CancellationToken cancelToken)
            throws InterruptedException, ExecutionException {
        long deadlineMs = System.currentTimeMillis() + Math.max(100L, timeoutMs);
        while (true) {
            if (cancelToken.isCancelled()) {
                future.cancel(true);
                throw new ModelException("MODEL_CANCELLED", "Model HTTP call cancelled via CancellationToken", false);
            }
            long remaining = deadlineMs - System.currentTimeMillis();
            if (remaining <= 0) {
                future.cancel(true);
                throw new ModelException("MODEL_TIMEOUT", "模型请求超时，请稍后重试", true);
            }
            long slice = Math.min(remaining, 50L);
            try {
                return future.get(slice, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ignored) {
                // Loop to re-check cancellation token and overall deadline
            }
        }
    }
}
