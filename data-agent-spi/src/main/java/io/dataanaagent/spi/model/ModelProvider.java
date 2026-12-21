package io.dataanaagent.spi.model;

import java.util.function.Consumer;

/**
 * Model-agnostic provider interface. Implementations adapt OpenAI-compatible gateways,
 * local runtimes, or deterministic offline mocks.
 */
public interface ModelProvider {
    String providerId();

    ModelResponse complete(String modelId, ModelRequest request);

    default ModelResponse stream(String modelId, ModelRequest request, Consumer<String> onChunk) {
        ModelResponse response = complete(modelId, request);
        if (onChunk != null && response.text() != null && !response.text().isEmpty()) {
            onChunk.accept(response.text());
        }
        return response;
    }
}
