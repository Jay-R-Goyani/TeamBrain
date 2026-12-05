package com.teambrain.shared;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * JSON over HTTP for model providers (embeddings, chat). Retries connection errors, 429 and 5xx
 * with backoff (Retry-After honoured, capped). Errors never include the API key or the request
 * body, which may contain document text.
 */
public final class ModelHttp {

    public static class ModelException extends RuntimeException {
        private final boolean retryable;

        public ModelException(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }

        public boolean retryable() {
            return retryable;
        }
    }

    private final HttpClient client;
    private final JsonMapper json;
    private final Duration timeout;
    private final int maxRetries;
    private final Traces traces;

    public ModelHttp(JsonMapper json, Duration timeout, int maxRetries) {
        this(json, timeout, maxRetries, Traces.NOOP);
    }

    public ModelHttp(JsonMapper json, Duration timeout, int maxRetries, Traces traces) {
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        this.json = json;
        this.timeout = timeout;
        this.maxRetries = maxRetries;
        this.traces = traces;
    }

    public JsonNode post(String url, Map<String, String> headers, Object body) {
        try (var step = traces.step("model http").tag("http.host", host(url)).tag("http.path", path(url))) {
            ModelException last = null;
            for (int attempt = 0; attempt <= maxRetries; attempt++) {
                step.tag("http.attempts", attempt + 1);
                try {
                    var response = client.send(request(url, headers, body).build(), HttpResponse.BodyHandlers.ofString());
                    step.tag("http.status", response.statusCode());
                    if (response.statusCode() / 100 == 2) {
                        step.tag("http.response_bytes", response.body().length());
                        return json.readTree(response.body());
                    }
                    last = new ModelException(describe(url, response.statusCode()), retryable(response.statusCode()));
                    if (!last.retryable()) {
                        step.fail("http " + response.statusCode());
                        throw last;
                    }
                    sleep(backoff(attempt, response.headers().firstValue("Retry-After").orElse(null)));
                } catch (IOException e) {
                    last = new ModelException("can't reach " + host(url) + ": " + e.getClass().getSimpleName(), true);
                    sleep(backoff(attempt, null));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    step.fail("interrupted");
                    throw new ModelException("interrupted", false);
                }
            }
            step.fail(last.getMessage());
            throw last;
        }
    }

    /** Streams newline-delimited JSON (Ollama) or SSE "data:" lines (OpenAI); one call per JSON line. */
    public void stream(String url, Map<String, String> headers, Object body, Consumer<JsonNode> onLine) {
        try (var step = traces.step("model http stream").tag("http.host", host(url)).tag("http.path", path(url))) {
            try {
                stream(url, headers, body, onLine, step);
            } catch (ModelException e) {
                step.fail(e.getMessage());
                throw e;
            }
        }
    }

    private void stream(String url, Map<String, String> headers, Object body, Consumer<JsonNode> onLine, Traces.Step step) {
        try {
            var response = client.send(request(url, headers, body).build(), HttpResponse.BodyHandlers.ofInputStream());
            step.tag("http.status", response.statusCode());
            if (response.statusCode() / 100 != 2) {
                response.body().close();
                throw new ModelException(describe(url, response.statusCode()), retryable(response.statusCode()));
            }
            try (InputStream in = response.body(); var reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                int lines = 0;
                while ((line = reader.readLine()) != null) {
                    String data = line.startsWith("data:") ? line.substring(5).strip() : line.strip();
                    if (data.isEmpty() || data.equals("[DONE]")) {
                        continue;
                    }
                    JsonNode node = json.readTree(data);
                    // Ollama and OpenAI-compatible servers report failures mid-stream as an "error" field;
                    // without this check a cut-off answer would look complete
                    if (node.has("error")) {
                        throw new ModelException(host(url) + " reported an error during the stream", false);
                    }
                    onLine.accept(node);
                    step.tag("http.stream_lines", ++lines);
                }
            }
        } catch (IOException e) {
            throw new ModelException("can't reach " + host(url) + ": " + e.getClass().getSimpleName(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelException("interrupted", false);
        }
    }

    private HttpRequest.Builder request(String url, Map<String, String> headers, Object body) {
        var b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        headers.forEach(b::header);
        return b;
    }

    private static boolean retryable(int status) {
        return status == 429 || status >= 500;
    }

    private static String describe(String url, int status) {
        return host(url) + " answered HTTP " + status;
    }

    private static String host(String url) {
        return URI.create(url).getHost();
    }

    private static String path(String url) {
        return URI.create(url).getPath();
    }

    private static long backoff(int attempt, String retryAfter) {
        if (retryAfter != null && retryAfter.matches("\\d+")) {
            return Math.min(Long.parseLong(retryAfter) * 1000, 30_000);
        }
        return Math.min(500L * (1L << attempt), 8_000);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelException("interrupted", false);
        }
    }
}
