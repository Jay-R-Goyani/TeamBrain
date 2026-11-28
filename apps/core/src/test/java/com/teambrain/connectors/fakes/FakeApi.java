package com.teambrain.connectors.fakes;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import tools.jackson.databind.json.JsonMapper;

/**
 * A tiny HTTP server standing in for Google, Atlassian and Slack. Routes are "METHOD /path" with
 * '*' matching one path segment. Every request is recorded.
 */
public final class FakeApi {

    public record Request(String method, String path, Map<String, String> query, Map<String, String> headers,
            String body, List<String> wildcards) {

        public String q(String name) {
            return query.get(name);
        }

        public String header(String name) {
            return headers.get(name.toLowerCase());
        }
    }

    public record Response(int status, String body, Map<String, String> headers) {
    }

    @FunctionalInterface
    public interface Handler {
        Response handle(Request request) throws Exception;
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpServer server;
    private final Map<String, Handler> routes = new LinkedHashMap<>();
    public final List<Request> requests = new CopyOnWriteArrayList<>();

    public FakeApi() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::serve);
        server.start();
    }

    public String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public synchronized FakeApi on(String method, String pattern, Handler handler) {
        routes.put(method + " " + pattern, handler);
        return this;
    }

    public synchronized void reset() {
        routes.clear();
        requests.clear();
    }

    public List<Request> calls(String method, String pathPrefix) {
        return requests.stream().filter(r -> r.method().equals(method) && r.path().startsWith(pathPrefix)).toList();
    }

    public static Response json(Object body) {
        return json(200, body);
    }

    public static Response json(int status, Object body) {
        return new Response(status, JSON.writeValueAsString(body), Map.of("Content-Type", "application/json"));
    }

    public static Response text(int status, String body, Map<String, String> headers) {
        return new Response(status, body, headers);
    }

    private void serve(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getRawPath();
            var query = new LinkedHashMap<String, String>();
            String raw = ex.getRequestURI().getRawQuery();
            if (raw != null) {
                for (String pair : raw.split("&")) {
                    int eq = pair.indexOf('=');
                    String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                    query.put(k, eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                }
            }
            var headers = new LinkedHashMap<String, String>();
            ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), v.getFirst()));
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (body.contains("=") && "application/x-www-form-urlencoded".equals(headers.get("content-type"))) {
                for (String pair : body.split("&")) {
                    int eq = pair.indexOf('=');
                    query.putIfAbsent(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                            URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                }
            }
            Response response;
            var match = match(ex.getRequestMethod(), URLDecoder.decode(path, StandardCharsets.UTF_8));
            var request = new Request(ex.getRequestMethod(), URLDecoder.decode(path, StandardCharsets.UTF_8), query,
                    headers, body, match == null ? List.of() : match.wildcards());
            requests.add(request);
            if (match == null) {
                response = json(404, Map.of("error", "no fake route for " + ex.getRequestMethod() + " " + path));
            } else {
                try {
                    response = match.handler().handle(request);
                } catch (Exception e) {
                    response = json(500, Map.of("error", String.valueOf(e)));
                }
            }
            byte[] out = response.body().getBytes(StandardCharsets.UTF_8);
            response.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
            ex.sendResponseHeaders(response.status(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                ex.getResponseBody().write(out);
            }
        }
    }

    private record Match(Handler handler, List<String> wildcards) {
    }

    private synchronized Match match(String method, String path) {
        String[] actual = path.split("/");
        for (var e : routes.entrySet()) {
            String[] parts = e.getKey().split(" ", 2);
            if (!parts[0].equals(method)) {
                continue;
            }
            String[] pattern = parts[1].split("/");
            if (pattern.length != actual.length) {
                continue;
            }
            var wildcards = new ArrayList<String>();
            boolean ok = true;
            for (int i = 0; i < pattern.length && ok; i++) {
                if (pattern[i].equals("*")) {
                    wildcards.add(actual[i]);
                } else {
                    ok = pattern[i].equals(actual[i]);
                }
            }
            if (ok) {
                return new Match(e.getValue(), wildcards);
            }
        }
        return null;
    }
}
