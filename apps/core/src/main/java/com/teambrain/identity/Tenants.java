package com.teambrain.identity;

import java.util.Optional;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Tenants {

    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;

    Tenants(JdbcClient jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    /** Suspends or reactivates a tenant. Suspended tenants' users can read nothing. */
    @Transactional
    public Tenant setStatus(String slug, String status) {
        if (!"active".equals(status) && !"suspended".equals(status)) {
            throw new IllegalArgumentException("status must be active or suspended");
        }
        var tenant = findBySlug(slug).orElseThrow(() -> new IllegalArgumentException("unknown tenant " + slug));
        int changed = jdbc.sql("UPDATE tenant SET status = ?, updated_at = now() WHERE id = ? AND status <> ?")
                .params(status, tenant.id(), status).update();
        if (changed > 0) {
            events.publishEvent(new TenantStatusChanged(tenant.id(), status));
        }
        return tenant;
    }

    public Optional<Tenant> findBySlug(String slug) {
        return jdbc.sql("SELECT id, slug, name FROM tenant WHERE slug = ?")
                .param(slug)
                .query(Tenant.class)
                .optional();
    }

    /** Whether the tenant may use TeamBrain at all (suspended tenants can't sign in to the API). */
    public boolean isActive(UUID id) {
        return jdbc.sql("SELECT status = 'active' FROM tenant WHERE id = ?").param(id).query(Boolean.class).optional()
                .orElse(false);
    }

    public Optional<Tenant> findById(UUID id) {
        return jdbc.sql("SELECT id, slug, name FROM tenant WHERE id = ?")
                .param(id)
                .query(Tenant.class)
                .optional();
    }

    /** Creates the tenant, or updates its name if the slug already exists. */
    public Tenant upsert(String slug, String name) {
        return jdbc.sql("""
                INSERT INTO tenant (slug, name) VALUES (?, ?)
                ON CONFLICT (slug) DO UPDATE SET name = EXCLUDED.name,
                    updated_at = CASE WHEN tenant.name IS DISTINCT FROM EXCLUDED.name THEN now() ELSE tenant.updated_at END
                RETURNING id, slug, name
                """)
                .params(slug, name)
                .query(Tenant.class)
                .single();
    }
}
