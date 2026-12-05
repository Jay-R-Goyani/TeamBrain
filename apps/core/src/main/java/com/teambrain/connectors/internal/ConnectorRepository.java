package com.teambrain.connectors.internal;

import com.teambrain.connectors.ConnectorView;
import com.teambrain.connectors.SyncResult;
import com.teambrain.connectors.spi.ConnectorDefinition;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
            SELECT c.id, c.tenant_id, t.slug, c.source_type, c.source_key, c.name, c.config::text AS config, c.enabled,
                   c.sync_interval_seconds, c.reconcile_interval_seconds, c.auth_state, c.created_at,
                   s.status, s.last_attempt_at, s.last_success_at, s.last_error, s.consecutive_failures,
                   s.last_run_stats::text AS stats, s.last_reconcile_at, s.last_reconcile_success_at,
                   s.permissions_synced_at, s.reconcile_failures, t.status AS tenant_status,
                   (SELECT coalesce(array_agg(name ORDER BY name), '{}') FROM connector_secret cs
                     WHERE cs.connector_id = c.id AND cs.name NOT LIKE 'oauth.%') AS secret_names,
                   (SELECT count(*) FILTER (WHERE deleted_at IS NULL) FROM document d
                     WHERE d.tenant_id = c.tenant_id AND d.source = c.source_key) AS live_docs,
                   (SELECT count(*) FILTER (WHERE deleted_at IS NOT NULL) FROM document d
                     WHERE d.tenant_id = c.tenant_id AND d.source = c.source_key) AS deleted_docs,
                   (SELECT count(*) FROM document d WHERE d.tenant_id = c.tenant_id AND d.source = c.source_key
                     AND d.deleted_at IS NULL AND d.permission_state = 'incomplete') AS quarantined_docs
            FROM connector c JOIN tenant t ON t.id = c.tenant_id
            LEFT JOIN sync_cursor s ON s.connector_id = c.id
            """;

    private final JdbcClient jdbc;
    private final JsonMapper json;

    ConnectorRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Row(ConnectorDefinition definition, boolean enabled, Integer syncIntervalSeconds,
            Integer reconcileIntervalSeconds, String authState, List<String> secretNames,
            ConnectorView.SyncStatus sync, ConnectorView.DocumentCounts documents, Instant createdAt,
            boolean tenantActive) {
    }

    public UUID insert(UUID tenantId, String type, String sourceKey, String name, Map<String, Object> config,
            boolean enabled, Integer intervalSeconds, Integer reconcileSeconds, String authState) {
        UUID id = jdbc.sql("""
                INSERT INTO connector (tenant_id, source_type, source_key, name, config, enabled, sync_interval_seconds,
                    reconcile_interval_seconds, auth_state)
                VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?) RETURNING id
                """)
                .params(tenantId, type, sourceKey, name, json.writeValueAsString(config), enabled, intervalSeconds,
                        reconcileSeconds, authState)
                .query(UUID.class).single();
        jdbc.sql("INSERT INTO sync_cursor (connector_id, tenant_id) VALUES (?, ?)").params(id, tenantId).update();
        return id;
    }

    public void update(UUID id, String name, Map<String, Object> config, Boolean enabled, Integer interval,
            Integer reconcile, boolean clearInterval, boolean clearReconcile) {
        jdbc.sql("""
                UPDATE connector SET
                    name = COALESCE(:name, name),
                    config = COALESCE(CAST(:config AS jsonb), config),
                    enabled = COALESCE(:enabled, enabled),
                    sync_interval_seconds = CASE WHEN :clearInterval THEN NULL ELSE COALESCE(:interval, sync_interval_seconds) END,
                    reconcile_interval_seconds = CASE WHEN :clearReconcile THEN NULL
                        ELSE COALESCE(:reconcile, reconcile_interval_seconds) END,
                    updated_at = now()
                WHERE id = :id
                """)
                .param("id", id).param("name", name)
                .param("config", config == null ? null : json.writeValueAsString(config))
                .param("enabled", enabled).param("interval", interval).param("reconcile", reconcile)
                .param("clearInterval", clearInterval).param("clearReconcile", clearReconcile)
                .update();
    }

    public void mergeConfig(UUID id, Map<String, Object> values) {
        jdbc.sql("UPDATE connector SET config = config || ?::jsonb, updated_at = now() WHERE id = ?")
                .params(json.writeValueAsString(values), id).update();
    }

    public void setAuthState(UUID id, String state) {
        jdbc.sql("UPDATE connector SET auth_state = ?, updated_at = now() WHERE id = ?").params(state, id).update();
    }

    public void delete(UUID id) {
        jdbc.sql("DELETE FROM connector WHERE id = ?").param(id).update();
    }

    /** Source keys already used in the workspace. */
    public java.util.Set<String> sourceKeys(UUID tenantId) {
        return new java.util.HashSet<>(jdbc.sql("SELECT source_key FROM connector WHERE tenant_id = ?").param(tenantId)
                .query(String.class).list());
    }

    public boolean existsForType(UUID tenantId, String type) {
        return jdbc.sql("SELECT count(*) FROM connector WHERE tenant_id = ? AND source_type = ?")
                .params(tenantId, type).query(Integer.class).single() > 0;
    }

    public Optional<Row> find(UUID id) {
        return jdbc.sql(SELECT + " WHERE c.id = ?").param(id).query(this::map).optional();
    }

    public Optional<Row> findByTenantAndType(UUID tenantId, String type) {
        // the workspace's first connector of the type (the one whose source key is the type)
        return jdbc.sql(SELECT + " WHERE c.tenant_id = ? AND c.source_key = ?").params(tenantId, type)
                .query(this::map).optional();
    }

    public List<Row> list(String tenantSlug) {
        return jdbc.sql(SELECT + " WHERE t.slug = ? ORDER BY c.created_at").param(tenantSlug).query(this::map).list();
    }

    /** Enabled connectors of active tenants (a suspended workspace isn't synced). */
    public List<Row> enabled() {
        return jdbc.sql(SELECT + " WHERE c.enabled AND t.status = 'active' ORDER BY s.last_attempt_at NULLS FIRST")
                .query(this::map).list();
    }

    /** Clears a credentials failure once the connector works again (or got new secrets). */
    public void clearReauthorization(UUID id) {
        jdbc.sql("""
                UPDATE connector SET auth_state = 'not_required', updated_at = now()
                WHERE id = ? AND auth_state = 'reauthorization_required'""").param(id).update();
    }

    public boolean hasPendingWebhooks(UUID connectorId) {
        return jdbc.sql("SELECT count(*) FROM webhook_event WHERE connector_id = ? AND processed_at IS NULL")
                .param(connectorId).query(Long.class).single() > 0;
    }

    // --- runs ---------------------------------------------------------------------------------

    public record RunStart(UUID runId, String cursor) {
    }

    /** Marks the connector running and returns where to continue from. Reconcile runs keep their id across resumes. */
    public RunStart startRun(UUID connectorId, boolean reconcile) {
        if (!reconcile) {
            String cursor = jdbc.sql("""
                    UPDATE sync_cursor SET status = 'running', last_attempt_at = now(), updated_at = now()
                    WHERE connector_id = ? RETURNING cursor""").param(connectorId)
                    .query((rs, n) -> rs.getString(1)).list().getFirst();
            return new RunStart(UUID.randomUUID(), cursor);
        }
        var row = jdbc.sql("""
                UPDATE sync_cursor SET status = 'running', last_reconcile_at = now(), updated_at = now(),
                    reconcile_run_id = COALESCE(reconcile_run_id, gen_random_uuid())
                WHERE connector_id = ? RETURNING reconcile_run_id, reconcile_cursor""").param(connectorId)
                .query((rs, n) -> new RunStart(rs.getObject(1, UUID.class), rs.getString(2))).list().getFirst();
        return row;
    }

    public void insertRun(UUID runId, ConnectorDefinition def, boolean reconcile, String trigger) {
        jdbc.sql("""
                INSERT INTO sync_run (id, connector_id, tenant_id, mode, trigger) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (id) DO UPDATE SET status = 'running', finished_at = NULL, error = NULL
                """).params(runId, def.id(), def.tenantId(), reconcile ? "reconcile" : "incremental", trigger).update();
    }

    public void saveProgress(UUID connectorId, boolean reconcile, String cursor, SyncResult.SyncStats stats) {
        jdbc.sql("UPDATE sync_cursor SET " + (reconcile ? "reconcile_cursor" : "cursor")
                        + " = ?, last_run_stats = ?::jsonb, updated_at = now() WHERE connector_id = ?")
                .params(cursor, json.writeValueAsString(stats.toMap()), connectorId).update();
    }

    public Instant runStartedAt(UUID runId) {
        return jdbc.sql("SELECT started_at FROM sync_run WHERE id = ?").param(runId).query(Timestamp.class).single()
                .toInstant();
    }

    public void permissionsConfirmed(UUID connectorId, Instant asOf) {
        jdbc.sql("""
                UPDATE sync_cursor SET permissions_synced_at = GREATEST(permissions_synced_at, ?)
                WHERE connector_id = ?""").params(Timestamp.from(asOf), connectorId).update();
    }

    /**
     * Records how a run ended. A reconcile that failed {@code restartReconcileAfter} times in a row
     * drops its saved position, so the next attempt starts a clean pass instead of resuming the
     * one that keeps failing.
     */
    public void finishRun(UUID connectorId, boolean reconcile, SyncResult result, int restartReconcileAfter) {
        boolean ok = result.status() == SyncResult.Status.SUCCEEDED;
        if (reconcile) {
            jdbc.sql("""
                    UPDATE sync_cursor SET
                        reconcile_failures = CASE WHEN :ok THEN 0 ELSE reconcile_failures + 1 END,
                        reconcile_cursor = CASE WHEN NOT :ok AND reconcile_failures + 1 >= :restart THEN NULL
                            ELSE reconcile_cursor END,
                        reconcile_run_id = CASE WHEN NOT :ok AND reconcile_failures + 1 >= :restart THEN NULL
                            ELSE reconcile_run_id END
                    WHERE connector_id = :id""")
                    .param("ok", ok).param("restart", Math.max(1, restartReconcileAfter)).param("id", connectorId)
                    .update();
        }
        jdbc.sql("""
                UPDATE sync_cursor SET status = ?, last_error = ?, last_run_stats = ?::jsonb, updated_at = now(),
                    last_success_at = CASE WHEN ? THEN now() ELSE last_success_at END,
                    consecutive_failures = CASE WHEN ? THEN 0 ELSE consecutive_failures + 1 END
                WHERE connector_id = ?
                """)
                .params(ok ? "succeeded" : "failed", result.error(), json.writeValueAsString(result.stats().toMap()),
                        ok, ok, connectorId)
                .update();
        if (reconcile && ok) {
            // the pass is complete: the next reconcile starts a fresh run from the beginning
            jdbc.sql("""
                    UPDATE sync_cursor SET reconcile_cursor = NULL, reconcile_run_id = NULL,
                        last_reconcile_success_at = now() WHERE connector_id = ?""").param(connectorId).update();
        }
        jdbc.sql("UPDATE sync_run SET status = ?, finished_at = now(), stats = ?::jsonb, error = ? WHERE id = ?")
                .params(ok ? "succeeded" : "failed", json.writeValueAsString(result.stats().toMap()), result.error(),
                        result.runId())
                .update();
    }

    /** Connectors with a run (or cursor) still marked running. */
    public List<UUID> withRunningRuns() {
        return jdbc.sql("""
                SELECT connector_id FROM sync_run WHERE status = 'running'
                UNION SELECT connector_id FROM sync_cursor WHERE status = 'running'""").query(UUID.class).list();
    }

    /**
     * Marks the connector's running runs as failed. Only call while holding its lock: then no
     * instance is running them, so they were cut off (crash, kill, shutdown). The cursor stays at
     * the last finished page, so the next run continues from there.
     */
    public int failInterrupted(UUID connectorId, String error) {
        int runs = jdbc.sql("""
                UPDATE sync_run SET status = 'failed', finished_at = now(), error = ?
                WHERE connector_id = ? AND status = 'running'""").params(error, connectorId).update();
        jdbc.sql("""
                UPDATE sync_cursor SET status = 'failed', last_error = ?, updated_at = now()
                WHERE connector_id = ? AND status = 'running'""").params(error, connectorId).update();
        return runs;
    }

    public record Purged(int oauthStates, int webhookEvents, int runs) {
    }

    /**
     * Expired OAuth requests, webhook events processed more than {@code webhookDays} ago, and runs
     * older than {@code runDays} beyond each connector's latest {@code keepRuns} (never a running
     * one, nor the run a resumable reconcile pass belongs to).
     */
    public Purged purge(int webhookDays, int runDays, int keepRuns) {
        int states = jdbc.sql("DELETE FROM oauth_state WHERE expires_at < now()").update();
        int events = jdbc.sql("""
                DELETE FROM webhook_event WHERE processed_at < now() - make_interval(days => ?)""")
                .param(webhookDays).update();
        int runs = jdbc.sql("""
                DELETE FROM sync_run r
                WHERE r.started_at < now() - make_interval(days => :days) AND r.status <> 'running'
                  AND NOT EXISTS (SELECT 1 FROM sync_cursor s WHERE s.reconcile_run_id = r.id)
                  AND r.id NOT IN (SELECT id FROM (
                      SELECT id, row_number() OVER (PARTITION BY connector_id ORDER BY started_at DESC) AS n
                      FROM sync_run) latest WHERE latest.n <= :keep)""")
                .param("days", runDays).param("keep", keepRuns).update();
        return new Purged(states, events, runs);
    }

    public int failedRunsSince(UUID tenantId, Instant since) {
        return jdbc.sql("SELECT count(*) FROM sync_run WHERE tenant_id = ? AND status = 'failed' AND started_at >= ?")
                .params(tenantId, Timestamp.from(since)).query(Integer.class).single();
    }

    public List<Map<String, Object>> runs(UUID connectorId, int limit) {
        return jdbc.sql("""
                SELECT id, mode, trigger, status, started_at, finished_at,
                       extract(epoch FROM (finished_at - started_at)) * 1000 AS duration_ms, stats::text AS stats, error
                FROM sync_run WHERE connector_id = ? ORDER BY started_at DESC LIMIT ?""")
                .params(connectorId, limit)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id"));
                    m.put("mode", rs.getString("mode"));
                    m.put("trigger", rs.getString("trigger"));
                    m.put("status", rs.getString("status"));
                    m.put("startedAt", instant(rs, "started_at"));
                    m.put("finishedAt", instant(rs, "finished_at"));
                    m.put("durationMs", rs.getObject("duration_ms") == null ? null : Math.round(rs.getDouble("duration_ms")));
                    m.put("stats", json.readValue(rs.getString("stats"), new TypeReference<Map<String, Object>>() { }));
                    m.put("error", rs.getString("error"));
                    return m;
                }).list();
    }

    // --- webhook hints -------------------------------------------------------------------------

    public record PendingHints(List<UUID> eventIds, List<String> hints) {
    }

    public PendingHints pendingHints(UUID connectorId) {
        var rows = jdbc.sql("""
                SELECT id, hints::text AS hints FROM webhook_event WHERE connector_id = ? AND processed_at IS NULL
                ORDER BY received_at LIMIT 1000""").param(connectorId).query().listOfRows();
        var ids = new ArrayList<UUID>();
        var hints = new LinkedHashSet<String>();
        for (var r : rows) {
            ids.add((UUID) r.get("id"));
            hints.addAll(json.readValue((String) r.get("hints"), new TypeReference<List<String>>() { }));
        }
        return new PendingHints(ids, List.copyOf(hints));
    }

    public void markProcessed(List<UUID> eventIds) {
        if (!eventIds.isEmpty()) {
            jdbc.sql("UPDATE webhook_event SET processed_at = now() WHERE id IN (:ids)").param("ids", eventIds).update();
        }
    }

    private Row map(ResultSet rs, int n) throws SQLException {
        Map<String, Object> config = json.readValue(rs.getString("config"), new TypeReference<>() { });
        String stats = rs.getString("stats");
        var definition = new ConnectorDefinition(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                rs.getString("slug"), rs.getString("source_type"), rs.getString("name"), config, rs.getString("source_key"));
        var sync = new ConnectorView.SyncStatus(rs.getString("status"), instant(rs, "last_attempt_at"),
                instant(rs, "last_success_at"), rs.getString("last_error"), rs.getInt("consecutive_failures"),
                stats == null ? Map.of() : json.readValue(stats, new TypeReference<Map<String, Object>>() { }),
                instant(rs, "last_reconcile_at"), instant(rs, "last_reconcile_success_at"),
                instant(rs, "permissions_synced_at"), rs.getInt("reconcile_failures"));
        var docs = new ConnectorView.DocumentCounts(rs.getLong("live_docs"), rs.getLong("deleted_docs"),
                rs.getLong("quarantined_docs"));
        return new Row(definition, rs.getBoolean("enabled"), (Integer) rs.getObject("sync_interval_seconds"),
                (Integer) rs.getObject("reconcile_interval_seconds"), rs.getString("auth_state"),
                List.of((String[]) rs.getArray("secret_names").getArray()), sync, docs, instant(rs, "created_at"),
                "active".equals(rs.getString("tenant_status")));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }
}
