package com.teambrain.answers.internal;

import com.teambrain.answers.ChatProvider;
import com.teambrain.shared.ModelHttp;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Any OpenAI-compatible /v1/chat/completions endpoint. */
class OpenAiChatProvider implements ChatProvider {

    private final ModelHttp http;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final double temperature;
    private final int maxOutputTokens;

    OpenAiChatProvider(ModelHttp http, String baseUrl, String apiKey, String model, double temperature,
            int maxOutputTokens) {
        this.http = http;
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.temperature = temperature;
        this.maxOutputTokens = maxOutputTokens;
    }

    @Override
    public String model() {
        return "openai/" + model;
    }

    @Override
    public String generate(Grounding g) {
        return http.post(baseUrl + "/v1/chat/completions", headers(), body(g, false))
                .path("choices").path(0).path("message").path("content").asString("");
    }

    @Override
    public String stream(Grounding g, Consumer<String> delta) {
        return complete(g, delta).text();
    }

    @Override
    public Completion complete(Grounding g, Consumer<String> delta) {
        var text = new StringBuilder();
        int[] counts = {-1, -1};
        http.stream(baseUrl + "/v1/chat/completions", headers(), body(g, true), line -> {
            String piece = line.path("choices").path(0).path("delta").path("content").asString("");
            if (!piece.isEmpty()) {
                text.append(piece);
                delta.accept(piece);
            }
            // with stream_options.include_usage the final chunk carries the counts
            if (line.has("usage") && line.path("usage").isObject()) {
                counts[0] = line.path("usage").path("prompt_tokens").asInt(-1);
                counts[1] = line.path("usage").path("completion_tokens").asInt(-1);
            }
        });
        String out = text.toString();
        return new Completion(out, counts[0] < 0 || counts[1] < 0 ? Usage.estimate(g, out)
                : new Usage(counts[0], counts[1], false));
    }

    private Map<String, String> headers() {
        return Map.of("Authorization", "Bearer " + apiKey);
    }

    private Map<String, Object> body(Grounding g, boolean stream) {
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("model", model);
        body.put("stream", stream);
        body.put("temperature", temperature);
        body.put("max_tokens", maxOutputTokens);
        if (stream) {
            body.put("stream_options", Map.of("include_usage", true));
        }
        body.put("messages", List.of(Map.of("role", "system", "content", g.systemPrompt()),
                Map.of("role", "user", "content", g.userPrompt())));
        return body;
    }
}
