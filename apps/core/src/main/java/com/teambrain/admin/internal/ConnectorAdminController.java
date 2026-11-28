package com.teambrain.admin.internal;

import com.teambrain.connectors.ConnectorErrors;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.ConnectorView;
import com.teambrain.connectors.CreateConnector;
import com.teambrain.connectors.UpdateConnector;
import com.teambrain.connectors.spi.ConnectionTest;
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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// Connector admin API. Requires a Keycloak token with the teambrain-admin realm role.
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
            @Min(60) Integer syncIntervalSeconds,
            @Min(300) Integer reconcileIntervalSeconds) {

        @Override
        public String toString() {
            return "CreateRequest[tenant=" + tenant + ", type=" + type + ", name=" + name + "]";
        }
    }

    @PostMapping
    ResponseEntity<ConnectorView> create(@Valid @RequestBody CreateRequest req) {
        var view = connectors.create(new CreateConnector(req.tenant(), req.type(), req.name(), req.config(),
                req.secrets(), req.enabled() == null || req.enabled(), req.syncIntervalSeconds(),
                req.reconcileIntervalSeconds()));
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

    record UpdateRequest(@Size(max = 100) String name, Map<String, Object> config, Boolean enabled,
            @Min(60) Integer syncIntervalSeconds, @Min(300) Integer reconcileIntervalSeconds,
            Boolean resetSyncInterval, Boolean resetReconcileInterval) {
    }

    @PatchMapping("/{id}")
    ConnectorView update(@PathVariable UUID id, @Valid @RequestBody UpdateRequest req) {
        return connectors.update(id, new UpdateConnector(req.name(), req.config(), req.enabled(),
                req.syncIntervalSeconds(), req.reconcileIntervalSeconds(), Boolean.TRUE.equals(req.resetSyncInterval()),
                Boolean.TRUE.equals(req.resetReconcileInterval())));
    }

    // values are write-only: the response lists secret names, never values
    @PutMapping("/{id}/secrets")
    ConnectorView secrets(@PathVariable UUID id, @RequestBody Map<String, String> values) {
        return connectors.putSecrets(id, values);
    }

    @DeleteMapping("/{id}")
    Map<String, Object> delete(@PathVariable UUID id) {
        return Map.of("connectorId", id, "deletedDocuments", connectors.delete(id));
    }

    @PostMapping("/{id}/test")
    ConnectionTest test(@PathVariable UUID id) {
        return connectors.testConnection(id);
    }

    @PostMapping("/{id}/authorize")
    Map<String, String> authorize(@PathVariable UUID id) {
        return Map.of("authorizationUrl", connectors.authorizationUrl(id));
    }

    @GetMapping("/{id}/runs")
    List<Map<String, Object>> runs(@PathVariable UUID id, @RequestParam(defaultValue = "20") int limit) {
        return connectors.runs(id, limit);
    }

    /** Starts a sync in the background; poll GET /{id} for its status. */
    @PostMapping("/{id}/sync")
    ResponseEntity<Map<String, Object>> sync(@PathVariable UUID id) {
        return started(id, false);
    }

    /** Full pass: re-reads everything and deletes what no longer exists at the source. */
    @PostMapping("/{id}/reconcile")
    ResponseEntity<Map<String, Object>> reconcile(@PathVariable UUID id) {
        return started(id, true);
    }

    private ResponseEntity<Map<String, Object>> started(UUID id, boolean reconcile) {
        connectors.startSync(id, reconcile, "manual");
        return ResponseEntity.accepted()
                .location(URI.create(ApiPaths.V1 + "/admin/connectors/" + id))
                .body(Map.of("connectorId", id, "mode", reconcile ? "reconcile" : "incremental", "status", "started"));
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
