package com.teambrain.permissions;

import com.teambrain.identity.Tenants;
import com.teambrain.identity.Users;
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

    CurrentUsers(Tenants tenants, Users users,
            @Value("${teambrain.auth.user-clients:teambrain-web}") List<String> clients) {
        this.tenants = tenants;
        this.users = users;
        this.clients = Set.copyOf(clients);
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
                .flatMap(t -> users.findBySubject(t.id(), subject))
                .filter(u -> "active".equals(u.status()))
                .map(u -> new CurrentUser(new UserRef(u.tenantId(), u.id()), slug, u.email(), u.displayName()));
    }
}
