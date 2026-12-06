package com.teambrain.permissions;

import com.teambrain.identity.Tenants;
import com.teambrain.identity.UserProvisioning;
import com.teambrain.identity.Users;
import com.teambrain.shared.Traces;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

/**
 * Who is calling, from the verified token only: the {@code tenant} claim (set by Keycloak from the
 * user's tenant attribute) and the subject ({@code app_user.idp_subject}). The client never names
 * a tenant or a user id; there is no request parameter that could pick another tenant.
 */
@Component
public class CurrentUsers {

    public static final String TENANT_CLAIM = "tenant";
    /** Realm role of a company's own administrators; it only ever applies to the tenant in the token. */
    public static final String WORKSPACE_ADMIN_ROLE = "teambrain-workspace-admin";

    private final Tenants tenants;
    private final Users users;
    private final Set<String> clients;
    private final UserProvisioning provisioning;
    private final boolean autoProvision;
    private final Traces traces;

    CurrentUsers(Tenants tenants, Users users, UserProvisioning provisioning,
            @Value("${teambrain.auth.user-clients:teambrain-web,teambrain-mcp}") List<String> clients,
            @Value("${teambrain.auth.auto-provision:false}") boolean autoProvision, Traces traces) {
        this.traces = traces;
        this.tenants = tenants;
        this.users = users;
        this.clients = Set.copyOf(clients);
        this.provisioning = provisioning;
        this.autoProvision = autoProvision;
    }

    public record CurrentUser(UserRef ref, String tenantSlug, String email, String displayName) {
    }

    public static boolean isWorkspaceAdmin(Authentication authentication) {
        return authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> ("ROLE_" + WORKSPACE_ADMIN_ROLE).equals(a.getAuthority()));
    }

    /** Empty if the token has no tenant, the tenant is unknown or suspended, or the user is unknown or disabled. */
    public Optional<CurrentUser> resolve(Authentication authentication) {
        if (!(authentication instanceof JwtAuthenticationToken token)) {
            return Optional.empty();
        }
        String slug = token.getToken().getClaimAsString(TENANT_CLAIM);
        String subject = token.getToken().getSubject();
        // only tokens issued to a user-facing client (azp), not e.g. a service account that happens
        // to carry the same claims
        String client = token.getToken().getClaimAsString("azp");
        if (slug == null || subject == null || client == null || !clients.contains(client)) {
            return Optional.empty();
        }
        return tenants.findBySlug(slug)
                .filter(t -> tenants.isActive(t.id()))
                .flatMap(t -> users.findBySubject(t.id(), subject)
                        .or(() -> autoProvision ? provisioning.provision(t.id(), signIn(token)) : Optional.empty()))
                .filter(u -> "active".equals(u.status()))
                .map(u -> {
                    // the request's trace now belongs to this workspace (Admin → Requests) and user
                    traces.identify(u.tenantId(), u.id());
                    return new CurrentUser(new UserRef(u.tenantId(), u.id()), slug, u.email(), u.displayName());
                });
    }

    private static UserProvisioning.SignIn signIn(JwtAuthenticationToken token) {
        var jwt = token.getToken();
        String name = jwt.getClaimAsString("name");
        return new UserProvisioning.SignIn(jwt.getSubject(), jwt.getClaimAsString("email"),
                Boolean.TRUE.equals(jwt.getClaimAsBoolean("email_verified")),
                name != null ? name : jwt.getClaimAsString("preferred_username"));
    }
}
