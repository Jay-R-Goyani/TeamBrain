package com.teambrain.platform.internal;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.MDC;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Adds the token's tenant (a slug, not personal data) to the log context, so operational logs can
 * be filtered per workspace. Never the user's name, email or the token itself.
 */
class TenantLogFilter extends OncePerRequestFilter {

    static final String MDC_KEY = "tenant";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String tenant = SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken jwt
                ? jwt.getToken().getClaimAsString("tenant")
                : null;
        if (tenant == null || tenant.length() > 64) {
            chain.doFilter(request, response);
            return;
        }
        MDC.put(MDC_KEY, tenant);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }
}
