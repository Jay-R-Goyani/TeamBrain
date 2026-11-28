package com.teambrain.connectors.internal;

import com.teambrain.connectors.ConnectorView;
import com.teambrain.connectors.SyncResult;
import com.teambrain.connectors.spi.ConnectorDefinition;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class ConnectorRepository {

    private static final String SELECT = """
            SELECT c.id, c.tenant_id, t.slug, c.source_type, c.name, c.config::text AS config, c.enabled,
                   c.sync_interval_seconds, c.created_at,
                   s.status, s.last_attempt_at, s.last_success_at, s.last_error, s.consecutive_failures,
                   s.last_run_stats::text AS stats,
                   (SELECT coalesce(array_agg(name ORDER BY name), '{}') FROM connector_secret cs
                     WHERE cs.connector_id = c.id) AS secret_names
            FROM connector c JOIN tenant t ON t.id = c.tenant_id
            LEFT JOIN sync_cursor s ON s.connector_id = c.id
            """;

    private final JdbcClient jdbc;
    private final JsonMapper json;

    ConnectorRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Row(ConnectorDefinition definition, ConnectorView view) {
    }

    public UUID insert(UUID tenantId, String type, String name, Map<String, Object> config, boolean enabled,
            Integer intervalSeconds) {
        UUID id = jdbc.sql("""
                INSERT INTO connector (tenant_id, source_type, name, config, enabled, sync_interval_seconds)
                VALUES (?, ?, ?, ?::jsonb, ?, ?) RETURNING id
                """)
                .params(tenantId, type, name, json.writeValueAsString(config), enabled, intervalSeconds)
                .query(UUID.class).single();
        jdbc.sql("INSERT INTO sync_cursor (connector_id, tenant_id) VALUES (?, ?)").params(id, tenantId).update();
        return id;
    }

    public void putSecret(UUID connectorId, UUID tenantId, String name, SecretCipher.Encrypted value) {
        jdbc.sql("""
                INSERT INTO connector_secret (connector_id, tenant_id, name, key_id, nonce, ciphertext)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (connector_id, name) DO UPDATE SET key_id = EXCLUDED.key_id, nonce = EXCLUDED.nonce,
                    ciphertext = EXCLUDED.ciphertext, updated_at = now()
                """)
                .params(connectorId, tenantId, name, value.keyId(), value.nonce(), value.ciphertext())
                .update();
    }

    public Optional<SecretCipher.Encrypted> secret(UUID connectorId, String name) {
        return jdbc.sql("SELECT key_id, nonce, ciphertext FROM connector_secret WHERE connector_id = ? AND name = ?")
                .params(connectorId, name)
                .query((rs, n) -> new SecretCipher.Encrypted(rs.getString(1), rs.getBytes(2), rs.getBytes(3)))
                .optional();
    }

    public boolean existsForType(UUID tenantId, String type) {
        return jdbc.sql("SELECT count(*) FROM connector WHERE tenant_id = ? AND source_type = ?")
                .params(tenantId, type).query(Integer.class).single() > 0;
    }

    public Optional<Row> find(UUID id) {
        return jdbc.sql(SELECT + " WHERE c.id = ?").param(id).query(this::map).optional();
    }

    public Optional<Row> findByTenantAndType(UUID tenantId, String type) {
        return jdbc.sql(SELECT + " WHERE c.tenant_id = ? AND c.source_type = ?").params(tenantId, type)
                .query(this::map).optional();
    }

    public List<Row> list(String tenantSlug) {
        return jdbc.sql(SELECT + " WHERE t.slug = ? ORDER BY c.created_at").param(tenantSlug).query(this::map).list();
    }

    /** Enabled connectors whose last attempt is older than their interval (or that never ran). */
    public List<UUID> findDue(Duration defaultInterval, Instant now) {
        return jdbc.sql("""
                SELECT c.id FROM connector c LEFT JOIN sync_cursor s ON s.connector_id = c.id
                WHERE c.enabled AND (s.last_attempt_at IS NULL OR s.last_attempt_at
                    + make_interval(secs => coalesce(c.sync_interval_seconds, ?)) <= ?)
                ORDER BY s.last_attempt_at NULLS FIRST
                """)
                .params(defaultInterval.toSeconds(), Timestamp.from(now))
                .query(UUID.class).list();
    }

    // --- sync state ---------------------------------------------------------------------------

    public String startRun(UUID connectorId) {
        return jdbc.sql("""
                UPDATE sync_cursor SET status = 'running', last_attempt_at = now(), updated_at = now()
                WHERE connector_id = ? RETURNING cursor
                """).param(connectorId).query((rs, n) -> rs.getString(1)).list().getFirst(); // cursor may be null
    }

    public void saveProgress(UUID connectorId, String cursor, SyncResult.SyncStats stats) {
        jdbc.sql("UPDATE sync_cursor SET cursor = ?, last_run_stats = ?::jsonb, updated_at = now() WHERE connector_id = ?")
                .params(cursor, json.writeValueAsString(stats.toMap()), connectorId).update();
    }

    public void finishRun(UUID connectorId, SyncResult result) {
        boolean ok = result.status() == SyncResult.Status.SUCCEEDED;
        jdbc.sql("""
                UPDATE sync_cursor SET status = ?, last_error = ?, last_run_stats = ?::jsonb, updated_at = now(),
                    last_success_at = CASE WHEN ? THEN now() ELSE last_success_at END,
                    consecutive_failures = CASE WHEN ? THEN 0 ELSE consecutive_failures + 1 END
                WHERE connector_id = ?
                """)
                .params(ok ? "succeeded" : "failed", result.error(), json.writeValueAsString(result.stats().toMap()),
                        ok, ok, connectorId)
                .update();
    }

    private Row map(ResultSet rs, int n) throws SQLException {
        Map<String, Object> config = json.readValue(rs.getString("config"), new TypeReference<>() { });
        String stats = rs.getString("stats");
        var definition = new ConnectorDefinition(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                rs.getString("slug"), rs.getString("source_type"), rs.getString("name"), config);
        var sync = new ConnectorView.SyncStatus(rs.getString("status"), instant(rs, "last_attempt_at"),
                instant(rs, "last_success_at"), rs.getString("last_error"), rs.getInt("consecutive_failures"),
                stats == null ? Map.of() : json.readValue(stats, new TypeReference<Map<String, Object>>() { }));
        Integer interval = (Integer) rs.getObject("sync_interval_seconds");
        var view = new ConnectorView(definition.id(), definition.tenantSlug(), definition.type(), definition.name(),
                config, rs.getBoolean("enabled"), interval, List.of((String[]) rs.getArray("secret_names").getArray()),
                sync, instant(rs, "created_at"));
        return new Row(definition, view);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }
}
