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
    private final int contextTokens;
    private final int maxOutputTokens;

    OllamaChatProvider(ModelHttp http, String baseUrl, String model, double temperature, int contextTokens,
            int maxOutputTokens) {
        this.http = http;
        this.baseUrl = baseUrl;
        this.model = model;
        this.temperature = temperature;
        this.contextTokens = contextTokens;
        this.maxOutputTokens = maxOutputTokens;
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
        return complete(g, delta).text();
    }

    @Override
    public Completion complete(Grounding g, Consumer<String> delta) {
        var text = new StringBuilder();
        int[] counts = {-1, -1};
        http.stream(baseUrl + "/api/chat", Map.of(), body(g, true), line -> {
            String piece = line.path("message").path("content").asString("");
            if (!piece.isEmpty()) {
                text.append(piece);
                delta.accept(piece);
            }
            // the last line ("done": true) carries the token counts
            if (line.path("done").asBoolean(false)) {
                counts[0] = line.path("prompt_eval_count").asInt(-1);
                counts[1] = line.path("eval_count").asInt(-1);
            }
        });
        String out = text.toString();
        return new Completion(out, counts[0] < 0 || counts[1] < 0 ? Usage.estimate(g, out)
                : new Usage(counts[0], counts[1], false));
    }

    // num_ctx: Ollama's default window (a few thousand tokens) silently cuts a long prompt, rules
    // and sources included; num_predict: a looping model stops instead of running to the timeout
    private Map<String, Object> body(Grounding g, boolean stream) {
        return Map.of("model", model, "stream", stream, "options", Map.of("temperature", temperature,
                        "num_ctx", contextTokens, "num_predict", maxOutputTokens),
                "messages", List.of(Map.of("role", "system", "content", g.systemPrompt()),
                        Map.of("role", "user", "content", g.userPrompt())));
    }
}
