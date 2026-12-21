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

    public record ConnectionTestResult(
            boolean ok,
            int httpStatus,
            long latencyMs,
            String resolvedModel,
            String message
    ) {}

    public ConnectionTestResult testConnection(String modelId, int timeoutMs) {
        long start = System.currentTimeMillis();
        try {
            ObjectNode payload = JSON.createObjectNode();
            payload.put("model", modelId);
            payload.put("max_tokens", 16);
            ArrayNode messages = payload.putArray("messages");
            messages.addObject().put("role", "user").put("content", "ping");

            String endpoint = config.baseUrl().endsWith("/")
                    ? config.baseUrl() + "chat/completions"
                    : config.baseUrl() + "/chat/completions";

            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMillis(Math.max(1000, timeoutMs)))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + config.apiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)))
                    .build();

            HttpResponse<String> resp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
            long latency = System.currentTimeMillis() - start;
            int status = resp.statusCode();
            if (status == 401 || status == 403) {
                return new ConnectionTestResult(false, status, latency, modelId,
                        "鉴权失败 (HTTP " + status + ")，请检查 API Key 是否有效");
            }
            if (status < 200 || status >= 300) {
                return new ConnectionTestResult(false, status, latency, modelId,
                        "模型端点返回错误 (HTTP " + status + ")，请检查 Base URL 与模型名称");
            }
            String resolved = modelId;
            try {
                JsonNode root = JSON.readTree(resp.body());
                resolved = root.path("model").asText(modelId);
            } catch (Exception ignored) {
                // Non-fatal if body is minimal
            }
            return new ConnectionTestResult(true, status, latency, resolved, "连接测试成功");
        } catch (java.net.http.HttpTimeoutException te) {
            return new ConnectionTestResult(false, 0, System.currentTimeMillis() - start, modelId,
                    "连接超时 (" + timeoutMs + "ms)，请检查模型服务网络与地址");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new ConnectionTestResult(false, 0, System.currentTimeMillis() - start, modelId,
                    "连接测试被中断");
        } catch (Exception ex) {
            return new ConnectionTestResult(false, 0, System.currentTimeMillis() - start, modelId,
                    "无法连接模型服务：" + ex.getClass().getSimpleName());
        }
    }

    @Override
    public ModelResponse stream(String modelId, ModelRequest request, java.util.function.Consumer<String> onChunk) {
        CancellationToken cancelToken = request.cancellationToken() == null
                ? CancellationToken.none() : request.cancellationToken();
        if (cancelToken.isCancelled()) {
            throw new ModelException("MODEL_CANCELLED", "Model request cancelled before dispatch", false);
        }
        long start = System.currentTimeMillis();
        CompletableFuture<HttpResponse<java.io.InputStream>> future = null;
        try {
            ObjectNode payload = JSON.createObjectNode();
            payload.put("model", modelId);
            payload.put("max_tokens", request.maxOutputTokens());
            payload.put("stream", true);
            payload.putObject("stream_options").put("include_usage", true);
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
                    .header("Accept", "text/event-stream, application/json")
                    .header("Authorization", "Bearer " + config.apiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)))
                    .build();

            future = httpClient.sendAsync(httpReq, HttpResponse.BodyHandlers.ofInputStream());
            HttpResponse<java.io.InputStream> resp = awaitStreamWithCancellation(future, request.timeoutMs(), cancelToken);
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

            String contentType = resp.headers().firstValue("content-type").orElse("").toLowerCase();
            if (!contentType.contains("text/event-stream")) {
                String bodyStr = new String(resp.body().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                ModelResponse nonStream = parseCompletionResponse(bodyStr, modelId, System.currentTimeMillis() - start);
                if (onChunk != null && !nonStream.text().isEmpty()) {
                    onChunk.accept(nonStream.text());
                }
                return nonStream;
            }

            StringBuilder fullText = new StringBuilder();
            String resolvedModel = modelId;
            String finishReason = "stop";
            ModelUsage usage = null;
            try (var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(resp.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (cancelToken.isCancelled()) {
                        throw new ModelException("MODEL_CANCELLED", "Model stream cancelled", false);
                    }
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || !trimmed.startsWith("data:")) continue;
                    String data = trimmed.substring(5).trim();
                    if ("[DONE]".equals(data)) break;
                    JsonNode chunk = JSON.readTree(data);
                    if (chunk.has("model") && !chunk.path("model").asText().isBlank()) {
                        resolvedModel = chunk.path("model").asText(resolvedModel);
                    }
                    JsonNode usageNode = chunk.path("usage");
                    if (usageNode.isObject()) {
                        usage = parseUsage(usageNode);
                    }
                    JsonNode choice = chunk.path("choices").path(0);
                    if (!choice.isMissingNode()) {
                        JsonNode deltaContent = choice.path("delta").path("content");
                        if (deltaContent.isTextual()) {
                            String delta = deltaContent.textValue();
                            if (!delta.isEmpty()) {
                                fullText.append(delta);
                                if (onChunk != null) onChunk.accept(delta);
                            }
                        }
                        if (choice.has("finish_reason") && !choice.path("finish_reason").isNull()) {
                            finishReason = choice.path("finish_reason").asText(finishReason);
                        }
                    }
                }
            }
            long latency = System.currentTimeMillis() - start;
            String text = fullText.toString();
            if ("length".equals(finishReason)) {
                throw new ModelException("MODEL_TRUNCATED", "模型输出超出长度限制，请缩小问题范围", false);
            }
            if (text.isBlank()) {
                throw new ModelException("MODEL_INVALID_RESPONSE", "模型流式响应缺少文本内容", false);
            }
            return new ModelResponse(text, resolvedModel, usage, finishReason, latency);
        } catch (InterruptedException ie) {
            if (future != null) future.cancel(true);
            Thread.currentThread().interrupt();
            throw new ModelException("MODEL_INTERRUPTED", "Model HTTP stream interrupted", false, ie);
        } catch (ModelException me) {
            throw me;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new ModelException("MODEL_INVALID_RESPONSE", "模型流式响应不是有效 JSON", false);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() == null ? ee : ee.getCause();
            if (cause instanceof java.net.http.HttpTimeoutException)
                throw new ModelException("MODEL_TIMEOUT", "模型请求超时，请稍后重试", true);
            throw new ModelException("MODEL_NETWORK_ERROR", "无法连接模型服务，请检查地址和网络", true);
        } catch (Exception ex) {
            throw new ModelException("MODEL_NETWORK_ERROR", "模型流式调用失败，请检查配置", true);
        }
    }

    private static ModelResponse parseCompletionResponse(String body, String modelId, long latency) throws com.fasterxml.jackson.core.JsonProcessingException {
        JsonNode root = JSON.readTree(body);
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
        ModelUsage usage = usageNode.isObject() ? parseUsage(usageNode) : null;
        return new ModelResponse(text, resolvedModel, usage, finishReason, latency);
    }

    private static ModelUsage parseUsage(JsonNode usageNode) {
        return new ModelUsage(
                usageNode.has("prompt_tokens") ? usageNode.get("prompt_tokens").asLong() : null,
                usageNode.has("completion_tokens") ? usageNode.get("completion_tokens").asLong() : null,
                usageNode.path("prompt_tokens_details").has("cached_tokens")
                        ? usageNode.path("prompt_tokens_details").get("cached_tokens").asLong() : null);
    }

    private static HttpResponse<java.io.InputStream> awaitStreamWithCancellation(
            CompletableFuture<HttpResponse<java.io.InputStream>> future,
            int timeoutMs,
            CancellationToken cancelToken)
            throws InterruptedException, ExecutionException {
        long deadlineMs = System.currentTimeMillis() + Math.max(100L, timeoutMs);
        while (true) {
            if (cancelToken.isCancelled()) {
                future.cancel(true);
                throw new ModelException("MODEL_CANCELLED", "Model HTTP stream cancelled via CancellationToken", false);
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
