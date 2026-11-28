package com.teambrain.connectors.http;

import com.teambrain.connectors.spi.ConnectorException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/*
 * HTTP for source APIs. 429 (or 503 + Retry-After) -> RATE_LIMITED, 5xx/IO -> TRANSIENT,
 * 401 -> refresh once then AUTH, 403 -> Forbidden, 404 -> NotFound. Error messages carry method,
 * path and status only, never the query, headers or body.
 */
public final class SourceHttp {

    /** Supplies the Authorization header; told when the server rejected it. */
    public interface Auth {
        String header() throws ConnectorException;

        default void rejected() {
        }

        static Auth bearer(TokenSource tokens) {
            return new Auth() {
                @Override
                public String header() throws ConnectorException {
                    return "Bearer " + tokens.token();
                }

                @Override
                public void rejected() {
                    tokens.invalidate();
                }
            };
        }

        static Auth basic(String user, String password) {
            String encoded = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
            return () -> "Basic " + encoded;
        }
    }

    public interface TokenSource {
        String token() throws ConnectorException;

        void invalidate();
    }

    public static class NotFound extends ConnectorException {
        public NotFound(String message) {
            super(Kind.PERMANENT, message, null, null);
        }
    }

    public static class Forbidden extends ConnectorException {
        public Forbidden(String message) {
            super(Kind.PERMANENT, message, null, null);
        }
    }

    /** Body exceeded the configured limit; nothing was kept. */
    public static class TooLarge extends ConnectorException {
        public TooLarge(String message) {
            super(Kind.PERMANENT, message, null, null);
        }
    }

    private static final Duration MAX_RETRY_AFTER = Duration.ofMinutes(10);

    private final HttpClient client;
    private final JsonMapper json;

    public SourceHttp(JsonMapper json) {
        this.json = json;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public JsonNode getJson(String url, Auth auth) throws ConnectorException {
        return json.readTree(send("GET", url, null, null, auth, Long.MAX_VALUE).body());
    }

    public JsonNode postJson(String url, Object body, Auth auth) throws ConnectorException {
        return json.readTree(send("POST", url, json.writeValueAsString(body), "application/json", auth,
                Long.MAX_VALUE).body());
    }

    public JsonNode postForm(String url, Map<String, String> form, Auth auth) throws ConnectorException {
        String encoded = form.entrySet().stream()
                .map(e -> enc(e.getKey()) + "=" + enc(e.getValue()))
                .collect(Collectors.joining("&"));
        return json.readTree(send("POST", url, encoded, "application/x-www-form-urlencoded", auth,
                Long.MAX_VALUE).body());
    }

    /** Raw bytes, refusing (TooLarge) anything over {@code maxBytes}. */
    public byte[] getBytes(String url, Auth auth, long maxBytes) throws ConnectorException {
        return send("GET", url, null, null, auth, maxBytes).bytes();
    }

    public record Raw(int status, byte[] bytes) {
        String body() {
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private Raw send(String method, String url, String body, String contentType, Auth auth, long maxBytes)
            throws ConnectorException {
        Raw r = attempt(method, url, body, contentType, auth, maxBytes);
        if (r.status() == 401 && auth != null) {
            auth.rejected(); // e.g. access token expired early: refresh and try once more
            r = attempt(method, url, body, contentType, auth, maxBytes);
            if (r.status() == 401) {
                throw ConnectorException.auth(describe(method, url) + " returned 401 after a token refresh");
            }
        }
        return r;
    }

    private Raw attempt(String method, String url, String body, String contentType, Auth auth, long maxBytes)
            throws ConnectorException {
        var builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                .header("Accept", "application/json");
        if (auth != null) {
            builder.header("Authorization", auth.header());
        }
        if (body != null) {
            builder.header("Content-Type", contentType).method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<InputStream> response;
        try {
            response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw ConnectorException.transientFailure(describe(method, url) + " failed: " + e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ConnectorException.transientFailure("interrupted", e);
        }
        int status = response.statusCode();
        byte[] bytes = read(response, maxBytes, method, url);
        if (status >= 200 && status < 300 || status == 401) {
            return new Raw(status, bytes);
        }
        String what = describe(method, url) + " returned " + status;
        Duration retryAfter = retryAfter(response);
        if (status == 429 || (status == 503 && retryAfter != null)) {
            throw ConnectorException.rateLimited(what, retryAfter);
        }
        if (status >= 500) {
            throw ConnectorException.transientFailure(what, null);
        }
        if (status == 403) {
            String error = new String(bytes, StandardCharsets.UTF_8);
            // Google reports quota exhaustion as 403 with these reasons
            if (error.contains("rateLimitExceeded") || error.contains("userRateLimitExceeded")) {
                throw ConnectorException.rateLimited(what, retryAfter);
            }
            throw new Forbidden(what);
        }
        if (status == 404 || status == 410) {
            throw new NotFound(what);
        }
        throw ConnectorException.permanent(what);
    }

    private static byte[] read(HttpResponse<InputStream> response, long maxBytes, String method, String url)
            throws ConnectorException {
        try (InputStream in = response.body()) {
            long declared = response.headers().firstValueAsLong("Content-Length").orElse(-1);
            if (declared > maxBytes) {
                throw new TooLarge(describe(method, url) + " is " + declared + " bytes, over the " + maxBytes + " limit");
            }
            byte[] bytes = in.readNBytes((int) Math.min(maxBytes == Long.MAX_VALUE ? Integer.MAX_VALUE - 8 : maxBytes + 1,
                    Integer.MAX_VALUE - 8));
            if (bytes.length > maxBytes) {
                throw new TooLarge(describe(method, url) + " is over the " + maxBytes + " byte limit");
            }
            return bytes;
        } catch (IOException e) {
            throw ConnectorException.transientFailure(describe(method, url) + " body read failed", e);
        }
    }

    static Duration retryAfter(HttpResponse<?> response) {
        var value = response.headers().firstValue("Retry-After");
        if (value.isEmpty()) {
            return null;
        }
        String v = value.get().trim();
        Duration d;
        try {
            d = Duration.ofSeconds(Long.parseLong(v));
        } catch (NumberFormatException e) {
            try {
                d = Duration.between(Instant.now(),
                        ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        if (d.isNegative()) {
            return Duration.ZERO;
        }
        return d.compareTo(MAX_RETRY_AFTER) > 0 ? MAX_RETRY_AFTER : d;
    }

    /** "GET /path" without host or query string. */
    static String describe(String method, String url) {
        try {
            return method + " " + URI.create(url).getPath();
        } catch (IllegalArgumentException e) {
            return method + " <url>";
        }
    }

    public static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
