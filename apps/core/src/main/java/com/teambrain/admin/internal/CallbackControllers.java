package com.teambrain.admin.internal;

import com.teambrain.connectors.ConnectorErrors;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.Webhooks;
import com.teambrain.platform.ApiPaths;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// Endpoints the sources call. No login: each request is checked by signature or OAuth state.
@RestController
class CallbackControllers {

    // Slack, Jira and Confluence events are a few KB
    static final int MAX_WEBHOOK_BYTES = 1024 * 1024;

    private final ConnectorService connectors;
    private final Webhooks webhooks;

    private final String webUrl;

    CallbackControllers(ConnectorService connectors, Webhooks webhooks,
            @Value("${teambrain.web.base-url}") String webUrl) {
        this.connectors = connectors;
        this.webhooks = webhooks;
        this.webUrl = webUrl.endsWith("/") ? webUrl.substring(0, webUrl.length() - 1) : webUrl;
    }

    /**
     * The provider sends the admin's browser here. Browsers go back to the web app's connections
     * page with the outcome; other clients (scripts, tests) get JSON.
     */
    @GetMapping(ApiPaths.V1 + "/oauth/callback")
    ResponseEntity<?> oauthCallback(@RequestParam(required = false) String state,
            @RequestParam(required = false) String code, @RequestParam(required = false) String error,
            @RequestHeader(value = HttpHeaders.ACCEPT, required = false) String accept) {
        boolean browser = accept != null && accept.contains(MediaType.TEXT_HTML_VALUE);
        try {
            if (error != null) {
                throw new ConnectorErrors.Invalid("authorization was not granted: " + error);
            }
            if (state == null || code == null) {
                throw new ConnectorErrors.Invalid("missing state or code");
            }
            var view = connectors.completeAuthorization(state, code);
            if (browser) {
                try {
                    connectors.startSync(view.id(), false, "authorized");
                } catch (ConnectorErrors.Conflict busy) {
                    // already running, or the server is at its sync limit: the scheduler starts it shortly
                }
                return backToConnections("connected=" + view.id());
            }
            return ResponseEntity.ok(Map.of("connectorId", view.id(), "authState", view.authState(),
                    "message", "Authorized. You can close this window."));
        } catch (ConnectorErrors.Invalid e) {
            if (!browser) {
                throw e;
            }
            String message = e.getMessage().length() > 200 ? e.getMessage().substring(0, 200) : e.getMessage();
            return backToConnections("error=" + URLEncoder.encode(message, StandardCharsets.UTF_8));
        }
    }

    private ResponseEntity<Void> backToConnections(String query) {
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(webUrl + "/admin/connections?" + query)).build();
    }

    @PostMapping(path = ApiPaths.V1 + "/webhooks/{connectorId}", produces = MediaType.TEXT_PLAIN_VALUE)
    ResponseEntity<String> webhook(@PathVariable UUID connectorId, HttpServletRequest request) throws IOException {
        // anyone can call this: read at most MAX_WEBHOOK_BYTES, whatever the sender claims
        if (request.getContentLengthLong() > MAX_WEBHOOK_BYTES) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body("payload too large");
        }
        byte[] body;
        try (InputStream in = request.getInputStream()) {
            body = in.readNBytes(MAX_WEBHOOK_BYTES + 1);
        }
        if (body.length > MAX_WEBHOOK_BYTES) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body("payload too large");
        }
        var headers = new HashMap<String, String>();
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name.toLowerCase(Locale.ROOT), request.getHeader(name));
        }
        var reply = webhooks.receive(connectorId, headers, body);
        return ResponseEntity.status(reply.status()).body(reply.body());
    }

    @ExceptionHandler(ConnectorErrors.Invalid.class)
    ProblemDetail invalid(ConnectorErrors.Invalid e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(ConnectorErrors.NotFound.class)
    ProblemDetail notFound(ConnectorErrors.NotFound e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }
}
