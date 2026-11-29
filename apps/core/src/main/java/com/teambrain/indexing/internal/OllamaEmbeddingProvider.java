package com.teambrain.indexing.internal;

import com.teambrain.indexing.EmbeddingProvider;
import com.teambrain.shared.ModelHttp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Ollama's /api/embed (local models such as nomic-embed-text). */
class OllamaEmbeddingProvider implements EmbeddingProvider {

    private final ModelHttp http;
    private final String baseUrl;
    private final String model;
    private final int dimensions;

    OllamaEmbeddingProvider(ModelHttp http, String baseUrl, String model, int dimensions) {
        this.http = http;
        this.baseUrl = baseUrl;
        this.model = model;
        this.dimensions = dimensions;
    }

    @Override
    public String model() {
        return "ollama/" + model;
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        JsonNode r = http.post(baseUrl + "/api/embed", Map.of(), Map.of("model", model, "input", texts, "truncate", true));
        return vectors(r.path("embeddings"));
    }

    static List<float[]> vectors(JsonNode arrays) {
        var out = new ArrayList<float[]>();
        arrays.forEach(a -> out.add(vector(a)));
        return out;
    }

    static float[] vector(JsonNode array) {
        float[] v = new float[array.size()];
        for (int i = 0; i < v.length; i++) {
            v[i] = (float) array.get(i).asDouble();
        }
        return v;
    }
}
