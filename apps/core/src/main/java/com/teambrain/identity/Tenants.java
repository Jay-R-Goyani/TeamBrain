package com.teambrain.identity;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class Tenants {

    private final JdbcClient jdbc;

    Tenants(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Tenant> findBySlug(String slug) {
        return jdbc.sql("SELECT id, slug, name FROM tenant WHERE slug = ?")
                .param(slug)
                .query(Tenant.class)
                .optional();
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
