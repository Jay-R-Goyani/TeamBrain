package com.teambrain.admin.internal;

import com.teambrain.audit.AuditLog;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.documents.DocumentAccess;
import com.teambrain.documents.DocumentPermissions;
import com.teambrain.documents.SourcePermissionCheck;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.identity.Users;
import com.teambrain.permissions.AccessDecision;
import com.teambrain.permissions.AccessPrincipals;
import com.teambrain.permissions.CacheState;
import com.teambrain.permissions.EffectivePrincipals;
import com.teambrain.permissions.PermissionsProperties;
import com.teambrain.permissions.SecurityEvent;
import com.teambrain.permissions.UserRef;
import com.teambrain.platform.ApiPaths;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/*
 * Permission debugging for admins (role teambrain-admin, like everything under /admin). Shows
 * principals, ACL metadata, decisions and titles, never document content. Every lookup is
 * scoped to the tenant named in the request.
 */
@RestController
@RequestMapping(ApiPaths.V1 + "/admin")
class PermissionAdminController {

    private final Tenants tenants;
    private final Users users;
    private final AccessPrincipals principals;
    private final DocumentAccess access;
    private final ConnectorService connectors;
    private final AuditLog audit;
    private final PermissionsProperties props;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    PermissionAdminController(Tenants tenants, Users users, AccessPrincipals principals, DocumentAccess access,
            ConnectorService connectors, AuditLog audit, PermissionsProperties props, ApplicationEventPublisher events,
            Clock clock) {
        this.tenants = tenants;
        this.users = users;
        this.principals = principals;
        this.access = access;
        this.connectors = connectors;
        this.audit = audit;
        this.props = props;
        this.events = events;
        this.clock = clock;
    }

    record UserPermissions(UUID userId, EffectivePrincipals.Status status, List<String> principals, List<String> groups,
            Instant computedAt, CacheState cache) {
    }

    @GetMapping("/permissions/users/{userId}")
    UserPermissions user(@PathVariable UUID userId, @RequestParam String tenant) {
        var user = new UserRef(tenant(tenant).id(), userId);
        var p = principals.principalsOf(user);
        return new UserPermissions(userId, p.status(), p.principals(), p.groups(), p.computedAt(),
                principals.cacheState(user));
    }

    @DeleteMapping("/permissions/users/{userId}/cache")
    ResponseEntity<Void> dropCache(@PathVariable UUID userId, @RequestParam String tenant, Principal admin) {
        var t = tenant(tenant);
        principals.invalidate(t.id(), List.of(userId));
        events.publishEvent(new SecurityEvent(t.id(), "admin:" + admin.getName(), "permissions.cache_dropped", "user",
                userId.toString(), Map.of()));
        return ResponseEntity.noContent().build();
    }

    // ids only: titles can be content (a Slack thread's title is its first message)
    record VisibleId(UUID id, String source, String externalId, String docType) {
    }

    @GetMapping("/permissions/users/{userId}/documents")
    List<VisibleId> visible(@PathVariable UUID userId, @RequestParam String tenant,
            @RequestParam(required = false) String title, @RequestParam(defaultValue = "50") int limit) {
        return access.visibleDocuments(new UserRef(tenant(tenant).id(), userId), title, limit).stream()
                .map(d -> new VisibleId(d.id(), d.source(), d.externalId(), d.docType())).toList();
    }

    @GetMapping("/permissions/users/{userId}/documents/{documentId}")
    AccessDecision canRead(@PathVariable UUID userId, @PathVariable UUID documentId, @RequestParam String tenant) {
        return access.canRead(new UserRef(tenant(tenant).id(), userId), documentId);
    }

    @GetMapping("/permissions/groups/{groupKey}/members")
    List<UUID> groupMembers(@PathVariable String groupKey, @RequestParam String tenant) {
        return users.groupMembers(tenant(tenant).id(), groupKey);
    }

    @GetMapping("/permissions/documents/{documentId}")
    ResponseEntity<DocumentPermissions> document(@PathVariable UUID documentId, @RequestParam String tenant) {
        return ResponseEntity.of(access.describe(tenant(tenant).id(), documentId));
    }

    record RefreshResult(SourcePermissionCheck.Status status, String detail, DocumentPermissions document) {
    }

    @PostMapping("/permissions/documents/{documentId}/refresh")
    ResponseEntity<RefreshResult> refresh(@PathVariable UUID documentId, @RequestParam String tenant, Principal admin) {
        var t = tenant(tenant);
        events.publishEvent(new SecurityEvent(t.id(), "admin:" + admin.getName(), "permissions.refresh_requested",
                "document", documentId.toString(), Map.of()));
        return access.refreshFromSource(t.id(), documentId)
                .map(r -> ResponseEntity.ok(new RefreshResult(r.status(), r.detail(),
                        access.describe(t.id(), documentId).orElse(null))))
                .orElse(ResponseEntity.notFound().build());
    }

    record ConnectorPermissionStatus(UUID connectorId, String name, String type, Instant permissionsSyncedAt,
            boolean stale, long quarantined) {
    }

    /** Per connector: when its permissions were last confirmed, and whether that's older than max-staleness. */
    @GetMapping("/permissions/status")
    List<ConnectorPermissionStatus> status(@RequestParam String tenant) {
        tenant(tenant);
        var limit = clock.instant().minus(props.maxStaleness());
        return connectors.list(tenant).stream()
                .map(c -> new ConnectorPermissionStatus(c.id(), c.name(), c.type(), c.sync().permissionsSyncedAt(),
                        c.sync().permissionsSyncedAt() == null || c.sync().permissionsSyncedAt().isBefore(limit),
                        c.documents().quarantined()))
                .toList();
    }

    record StatusRequest(String status) {
    }

    @PutMapping("/users/{userId}/status")
    Users.User setStatus(@PathVariable UUID userId, @RequestParam String tenant, @RequestBody StatusRequest req) {
        return users.setStatus(tenant(tenant).id(), userId, req.status());
    }

    @PutMapping("/tenants/{slug}/status")
    Map<String, String> setTenantStatus(@PathVariable String slug, @RequestBody StatusRequest req) {
        tenants.setStatus(slug, req.status());
        return Map.of("tenant", slug, "status", req.status());
    }

    @GetMapping("/audit")
    List<AuditLog.Entry> audit(@RequestParam String tenant, @RequestParam(required = false) String action,
            @RequestParam(defaultValue = "100") int limit) {
        return audit.recent(tenant(tenant).id(), action, limit);
    }

    private Tenant tenant(String slug) {
        return tenants.findBySlug(slug).orElseThrow(() -> new IllegalArgumentException("unknown tenant " + slug));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail invalid(IllegalArgumentException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }
}
