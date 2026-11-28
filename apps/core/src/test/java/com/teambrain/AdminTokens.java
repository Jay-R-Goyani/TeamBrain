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

    public static RequestPostProcessor user() {
        return jwt().jwt(j -> j.claim("preferred_username", "test-user"));
    }
}
