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

    OpenAiChatProvider(ModelHttp http, String baseUrl, String apiKey, String model, double temperature) {
        this.http = http;
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.temperature = temperature;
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
        var text = new StringBuilder();
        http.stream(baseUrl + "/v1/chat/completions", headers(), body(g, true), line -> {
            String piece = line.path("choices").path(0).path("delta").path("content").asString("");
            if (!piece.isEmpty()) {
                text.append(piece);
                delta.accept(piece);
            }
        });
        return text.toString();
    }

    private Map<String, String> headers() {
        return Map.of("Authorization", "Bearer " + apiKey);
    }

    private Map<String, Object> body(Grounding g, boolean stream) {
        return Map.of("model", model, "stream", stream, "temperature", temperature,
                "messages", List.of(Map.of("role", "system", "content", g.systemPrompt()),
                        Map.of("role", "user", "content", g.userPrompt())));
    }
}
