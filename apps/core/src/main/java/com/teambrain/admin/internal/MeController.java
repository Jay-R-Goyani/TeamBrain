package com.teambrain.admin.internal;

import com.teambrain.connectors.ConnectorService;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.permissions.CurrentUsers;
import com.teambrain.platform.ApiPaths;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Tag(name = "Session")
class MeController {

    private final CurrentUsers currentUsers;
    private final Tenants tenants;
    private final ConnectorService connectors;

    MeController(CurrentUsers currentUsers, Tenants tenants, ConnectorService connectors) {
        this.currentUsers = currentUsers;
        this.tenants = tenants;
        this.connectors = connectors;
    }

    /**
     * {@code demo}: the workspace holds generated sample data (it has the Kayzen sample connector), so
     * the app can say so. {@code admin}: the user manages this workspace (Keycloak role).
     */
    record Me(String tenant, String email, String displayName, String workspaceName, boolean demo, boolean admin) {
    }

    @Operation(summary = "The signed-in user and their workspace (403 when the token maps to no active TeamBrain user)")
    @GetMapping(ApiPaths.V1 + "/me")
    Me me(Authentication auth) {
        var user = currentUsers.resolve(auth)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "no TeamBrain user for this token"));
        String name = tenants.findBySlug(user.tenantSlug()).map(Tenant::name).orElse(user.tenantSlug());
        return new Me(user.tenantSlug(), user.email(), user.displayName(), name, isDemo(connectors, user.tenantSlug()),
                CurrentUsers.isWorkspaceAdmin(auth));
    }

    static boolean isDemo(ConnectorService connectors, String tenantSlug) {
        return connectors.list(tenantSlug).stream().anyMatch(c -> Integrations.KAYZEN.equals(c.type()));
    }
}
