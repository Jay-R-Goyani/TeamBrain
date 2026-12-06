package com.teambrain.platform.internal;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.util.matcher.RequestMatcher;

// only when there is a web server (the seed/ingest tasks run without one)
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class SecurityConfiguration {

    @Bean
    SecurityFilterChain api(HttpSecurity http, Environment env) throws Exception {
        http.csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/api/v1/ping").permitAll()
                        // metrics only on a separate management port, which a deployment keeps off the
                        // public network; on the API port they need the platform admin role
                        .requestMatchers(managementPort(env)).permitAll()
                        .requestMatchers("/actuator/**").hasRole("teambrain-admin")
                        // the API contract itself (no data)
                        .requestMatchers("/v3/api-docs", "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        // these check their own credentials: webhook signatures and single-use OAuth state
                        .requestMatchers(HttpMethod.POST, "/api/v1/webhooks/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/oauth/callback").permitAll()
                        // the platform admin role, and only in tokens of the admin client: Keycloak's own
                        // clients (admin-cli allows password grants) could otherwise carry the role
                        .requestMatchers("/api/v1/admin/**").access(platformAdmin(env))
                        // a company's own admins; the controller also requires an active user of the token's tenant
                        .requestMatchers("/api/v1/workspace/**").hasRole("teambrain-workspace-admin")
                        // machine-to-machine API of the Python workers: their role, and only in tokens of the
                        // worker client (the role on a person, or in another client's token, isn't enough)
                        .requestMatchers("/api/v1/internal/**").access(worker(env))
                        .anyRequest().authenticated())
                .oauth2ResourceServer(o -> o.jwt(j -> j.jwtAuthenticationConverter(keycloakRoles())))
                .addFilterAfter(new TenantLogFilter(), BearerTokenAuthenticationFilter.class);
        return http.build();
    }

    static AuthorizationManager<RequestAuthorizationContext> platformAdmin(Environment env) {
        return roleFromClient(env, "teambrain-admin", "teambrain.auth.admin-clients", "teambrain-admin-cli");
    }

    static AuthorizationManager<RequestAuthorizationContext> worker(Environment env) {
        return roleFromClient(env, "teambrain-worker", "teambrain.auth.worker-clients", "teambrain-worker");
    }

    // the realm role, in a token issued to one of the configured clients (azp)
    private static AuthorizationManager<RequestAuthorizationContext> roleFromClient(Environment env, String roleName,
            String clientsProperty, String defaultClient) {
        var clients = Set.of(env.getProperty(clientsProperty, String[].class, new String[] {defaultClient}));
        return (authentication, context) -> {
            var auth = authentication.get();
            boolean role = auth != null && auth.getAuthorities().stream()
                    .anyMatch(a -> ("ROLE_" + roleName).equals(a.getAuthority()));
            String azp = auth instanceof JwtAuthenticationToken jwt ? jwt.getToken().getClaimAsString("azp") : null;
            boolean client = azp != null && clients.contains(azp);
            return new AuthorizationDecision(role && client);
        };
    }

    // requests that arrived on management.server.port, when that differs from the API port
    static RequestMatcher managementPort(Environment env) {
        Integer management = env.getProperty("management.server.port", Integer.class);
        Integer server = env.getProperty("server.port", Integer.class, 8080);
        if (management == null || management.equals(server) || management <= 0) {
            return request -> false;
        }
        return request -> request.getLocalPort() == management && request.getRequestURI().startsWith("/actuator/");
    }

    // Keycloak puts realm roles in realm_access.roles
    static Converter<Jwt, AbstractAuthenticationToken> keycloakRoles() {
        return jwt -> {
            Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
            Object roles = realmAccess == null ? null : realmAccess.get("roles");
            Collection<GrantedAuthority> authorities = roles instanceof List<?> list
                    ? list.stream().map(r -> (GrantedAuthority) new SimpleGrantedAuthority("ROLE_" + r)).toList()
                    : List.of();
            return new JwtAuthenticationToken(jwt, authorities, jwt.getClaimAsString("preferred_username"));
        };
    }
}
