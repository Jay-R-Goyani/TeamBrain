package com.teambrain.indexing.internal;

import com.teambrain.indexing.EmbeddingProvider;
import com.teambrain.shared.ModelHttp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Any OpenAI-compatible /v1/embeddings endpoint (OpenAI, Azure-style gateways, vLLM, LM Studio). */
class OpenAiEmbeddingProvider implements EmbeddingProvider {

    private final ModelHttp http;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int dimensions;

    OpenAiEmbeddingProvider(ModelHttp http, String baseUrl, String apiKey, String model, int dimensions) {
        this.http = http;
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.dimensions = dimensions;
    }

    @Override
    public String model() {
        return "openai/" + model;
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        JsonNode r = http.post(baseUrl + "/v1/embeddings", Map.of("Authorization", "Bearer " + apiKey),
                Map.of("model", model, "input", texts, "dimensions", dimensions));
        var out = new ArrayList<float[]>();
        r.path("data").forEach(d -> out.add(OllamaEmbeddingProvider.vector(d.path("embedding"))));
        return out;
    }
}
