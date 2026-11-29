package com.teambrain;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

// Stand-ins for Keycloak tokens in MockMvc tests.
public final class AdminTokens {

    private AdminTokens() {
    }

    public static RequestPostProcessor admin() {
        return jwt().jwt(j -> j.claim("preferred_username", "test-admin"))
                .authorities(new SimpleGrantedAuthority("ROLE_teambrain-admin"));
    }

    /** An end user's token: subject = app_user.idp_subject, tenant claim from Keycloak. */
    public static RequestPostProcessor employee(String tenant, String subject) {
        return jwt().jwt(j -> j.subject(subject).claim("tenant", tenant).claim("azp", "teambrain-web"));
    }

    /** An employee who also administers their own workspace (Keycloak teambrain-workspace-admin). */
    public static RequestPostProcessor workspaceAdmin(String tenant, String subject) {
        return jwt().jwt(j -> j.subject(subject).claim("tenant", tenant).claim("azp", "teambrain-web"))
                .authorities(new SimpleGrantedAuthority("ROLE_teambrain-workspace-admin"));
    }

    public static RequestPostProcessor user() {
        return jwt().jwt(j -> j.claim("preferred_username", "test-user"));
    }
}
