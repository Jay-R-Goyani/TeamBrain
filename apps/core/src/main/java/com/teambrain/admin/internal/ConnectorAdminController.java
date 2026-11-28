package com.teambrain.admin.internal;

import com.teambrain.connectors.ConnectorErrors;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.ConnectorView;
import com.teambrain.connectors.CreateConnector;
import com.teambrain.platform.ApiPaths;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Minimal connector admin API.
 *
 * <p><b>Not authenticated yet</b> (authentication arrives with Keycloak integration in M2).
 * Until then the app only listens on 127.0.0.1; don't expose it.
 */
@RestController
@RequestMapping(ApiPaths.V1 + "/admin/connectors")
class ConnectorAdminController {

    private final ConnectorService connectors;

    ConnectorAdminController(ConnectorService connectors) {
        this.connectors = connectors;
    }

    record CreateRequest(
            @NotBlank String tenant,
            @NotBlank @Pattern(regexp = "[a-z][a-z0-9-]*") String type,
            @NotBlank @Size(max = 100) String name,
            Map<String, Object> config,
            Map<String, String> secrets,
            Boolean enabled,
            @Min(60) Integer syncIntervalSeconds) {

        @Override
        public String toString() {
            return "CreateRequest[tenant=" + tenant + ", type=" + type + ", name=" + name + "]";
        }
    }

    @PostMapping
    ResponseEntity<ConnectorView> create(@Valid @RequestBody CreateRequest req) {
        var view = connectors.create(new CreateConnector(req.tenant(), req.type(), req.name(), req.config(),
                req.secrets(), req.enabled() == null || req.enabled(), req.syncIntervalSeconds()));
        return ResponseEntity.created(URI.create(ApiPaths.V1 + "/admin/connectors/" + view.id())).body(view);
    }

    @GetMapping
    List<ConnectorView> list(@RequestParam String tenant) {
        return connectors.list(tenant);
    }

    @GetMapping("/{id}")
    ConnectorView get(@PathVariable UUID id) {
        return connectors.get(id);
    }

    /** Starts a sync in the background; poll GET /{id} for its status. */
    @PostMapping("/{id}/sync")
    ResponseEntity<Map<String, Object>> sync(@PathVariable UUID id) {
        connectors.startSync(id);
        return ResponseEntity.accepted()
                .location(URI.create(ApiPaths.V1 + "/admin/connectors/" + id))
                .body(Map.of("connectorId", id, "status", "started"));
    }

    @ExceptionHandler(ConnectorErrors.NotFound.class)
    ProblemDetail notFound(ConnectorErrors.NotFound e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(ConnectorErrors.Invalid.class)
    ProblemDetail invalid(ConnectorErrors.Invalid e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(ConnectorErrors.Conflict.class)
    ProblemDetail conflict(ConnectorErrors.Conflict e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }
}
