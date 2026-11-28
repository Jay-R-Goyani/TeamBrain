package com.teambrain.admin.internal;

import com.teambrain.connectors.ConnectorErrors;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.Webhooks;
import com.teambrain.platform.ApiPaths;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// Endpoints the sources call. No login: each request is checked by signature or OAuth state.
@RestController
class CallbackControllers {

    private final ConnectorService connectors;
    private final Webhooks webhooks;

    CallbackControllers(ConnectorService connectors, Webhooks webhooks) {
        this.connectors = connectors;
        this.webhooks = webhooks;
    }

    @GetMapping(ApiPaths.V1 + "/oauth/callback")
    Map<String, Object> oauthCallback(@RequestParam(required = false) String state,
            @RequestParam(required = false) String code, @RequestParam(required = false) String error) {
        if (error != null) {
            throw new ConnectorErrors.Invalid("authorization was not granted: " + error);
        }
        if (state == null || code == null) {
            throw new ConnectorErrors.Invalid("missing state or code");
        }
        var view = connectors.completeAuthorization(state, code);
        return Map.of("connectorId", view.id(), "authState", view.authState(),
                "message", "Authorized. You can close this window.");
    }

    @PostMapping(path = ApiPaths.V1 + "/webhooks/{connectorId}", produces = MediaType.TEXT_PLAIN_VALUE)
    ResponseEntity<String> webhook(@PathVariable UUID connectorId, @RequestBody byte[] body,
            HttpServletRequest request) {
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
