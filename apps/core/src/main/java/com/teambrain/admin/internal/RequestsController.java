package com.teambrain.admin.internal;

import com.teambrain.identity.Tenants;
import com.teambrain.identity.Users;
import com.teambrain.observability.RequestTraces;
import com.teambrain.permissions.CurrentUsers;
import com.teambrain.platform.ApiPaths;
import com.teambrain.shared.Traces;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Admin → Requests: a workspace's recent requests, each with its steps down to every model call
 * (timings, tokens, time to first token, outcomes; never content). Workspace administrators only,
 * always their own workspace. Reading traces isn't itself traced, so the page doesn't fill its own list.
 */
@RestController
@RequestMapping(ApiPaths.V1 + "/workspace/requests")
@Tag(name = "Workspace administration")
class RequestsController {

    private final CurrentUsers currentUsers;
    private final Tenants tenants;
    private final Users users;
    private final RequestTraces requests;
    private final Traces traces;

    RequestsController(CurrentUsers currentUsers, Tenants tenants, Users users, RequestTraces requests, Traces traces) {
        this.currentUsers = currentUsers;
        this.tenants = tenants;
        this.users = users;
        this.requests = requests;
        this.traces = traces;
    }

    record RequestRow(RequestTraces.Request request, String userName) {
    }

    record TraceView(RequestTraces.Request request, String userName, List<RequestTraces.Span> spans) {
    }

    @Operation(summary = "Recent requests of this workspace with their model calls (newest first)")
    @GetMapping
    List<RequestRow> recent(Authentication auth, @RequestParam(required = false) Instant before,
            @RequestParam(required = false) UUID user, @RequestParam(defaultValue = "false") boolean errors,
            @RequestParam(defaultValue = "false") boolean llm, @RequestParam(required = false) Long minMs,
            @RequestParam(required = false) String id, @RequestParam(defaultValue = "50") int limit) {
        UUID tenant = tenant(auth);
        var found = requests.recent(tenant, new RequestTraces.Filter(before, user, errors, llm, minMs, id), limit);
        var names = new HashMap<UUID, String>();
        return found.stream().map(r -> new RequestRow(r, name(tenant, r.userId(), names))).toList();
    }

    @Operation(summary = "One request: every step (search, permission checks, model calls) with timings")
    @GetMapping("/{traceId}")
    TraceView trace(Authentication auth, @PathVariable String traceId) {
        UUID tenant = tenant(auth);
        var trace = requests.trace(tenant, traceId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request not found"));
        return new TraceView(trace.request(), name(tenant, trace.request().userId(), new HashMap<>()), trace.spans());
    }

    @Operation(summary = "Requests and model calls of the last hours: volume, failures, latency, tokens by model")
    @GetMapping("/stats")
    RequestTraces.Stats stats(Authentication auth, @RequestParam(defaultValue = "24") int hours) {
        UUID tenant = tenant(auth);
        int h = Math.min(Math.max(hours, 1), 24 * 30);
        return requests.stats(tenant, Instant.now().minus(Duration.ofHours(h)));
    }

    private UUID tenant(Authentication auth) {
        var user = currentUsers.resolve(auth)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "no TeamBrain user for this token"));
        if (!CurrentUsers.isWorkspaceAdmin(auth)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "workspace administrators only");
        }
        traces.exclude();
        return tenants.findBySlug(user.tenantSlug()).orElseThrow().id();
    }

    private String name(UUID tenant, UUID userId, Map<UUID, String> cache) {
        if (userId == null) {
            return null;
        }
        return cache.computeIfAbsent(userId, id -> users.find(tenant, id).map(Users.User::displayName).orElse(null));
    }
}
