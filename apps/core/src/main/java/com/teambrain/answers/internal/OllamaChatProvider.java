package com.teambrain.answers.internal;

import com.teambrain.answers.ChatProvider;
import com.teambrain.shared.ModelHttp;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Ollama /api/chat, for local models. */
class OllamaChatProvider implements ChatProvider {

    private final ModelHttp http;
    private final String baseUrl;
    private final String model;
    private final double temperature;

    OllamaChatProvider(ModelHttp http, String baseUrl, String model, double temperature) {
        this.http = http;
        this.baseUrl = baseUrl;
        this.model = model;
        this.temperature = temperature;
    }

    @Override
    public String model() {
        return "ollama/" + model;
    }

    @Override
    public String generate(Grounding g) {
        return http.post(baseUrl + "/api/chat", Map.of(), body(g, false)).path("message").path("content").asString("");
    }

    @Override
    public String stream(Grounding g, Consumer<String> delta) {
        var text = new StringBuilder();
        http.stream(baseUrl + "/api/chat", Map.of(), body(g, true), line -> {
            String piece = line.path("message").path("content").asString("");
            if (!piece.isEmpty()) {
                text.append(piece);
                delta.accept(piece);
            }
        });
        return text.toString();
    }

    private Map<String, Object> body(Grounding g, boolean stream) {
        return Map.of("model", model, "stream", stream, "options", Map.of("temperature", temperature),
                "messages", List.of(Map.of("role", "system", "content", g.systemPrompt()),
                        Map.of("role", "user", "content", g.userPrompt())));
    }
}
