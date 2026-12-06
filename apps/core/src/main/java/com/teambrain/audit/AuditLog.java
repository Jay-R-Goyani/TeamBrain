package com.teambrain.audit;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Writes and reads {@code audit_event}. Metadata only: ids, reasons, counts. */
@Service
public class AuditLog {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    AuditLog(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Entry(long id, UUID tenantId, Instant occurredAt, String actor, String action, String subjectType,
            String subjectId, Map<String, Object> details) {
    }

    public void record(UUID tenantId, String actor, String action, String subjectType, String subjectId,
            Map<String, Object> details) {
        jdbc.sql("""
                INSERT INTO audit_event (tenant_id, actor, action, subject_type, subject_id, details)
                VALUES (?, ?, ?, ?, ?, ?::jsonb)""")
                .params(tenantId, actor, action, subjectType, subjectId, json.writeValueAsString(details))
                .update();
    }

    /**
     * Newest events whose action group (the part before the first dot: agent, action, sensitive, ...)
     * is one of {@code groups}, or with {@code exclude}, is none of them.
     */
    public List<Entry> recentByGroup(UUID tenantId, List<String> groups, boolean exclude, int limit) {
        return jdbc.sql("""
                SELECT id, tenant_id, occurred_at, actor, action, subject_type, subject_id, details::text AS details
                FROM audit_event
                WHERE tenant_id = :t AND (split_part(action, '.', 1) = ANY(CAST(:g AS text[]))) <> :exclude
                ORDER BY occurred_at DESC, id DESC LIMIT :limit""")
                .param("t", tenantId).param("g", groups.toArray(String[]::new)).param("exclude", exclude)
                .param("limit", Math.min(Math.max(limit, 1), 1000))
                .query(this::entry)
                .list();
    }

    private Entry entry(ResultSet rs, int row) throws SQLException {
        return new Entry(rs.getLong("id"), rs.getObject("tenant_id", UUID.class),
                rs.getTimestamp("occurred_at").toInstant(), rs.getString("actor"), rs.getString("action"),
                rs.getString("subject_type"), rs.getString("subject_id"),
                json.readValue(rs.getString("details"), new TypeReference<Map<String, Object>>() { }));
    }

    public List<Entry> recent(UUID tenantId, String action, int limit) {
        return jdbc.sql("""
                SELECT id, tenant_id, occurred_at, actor, action, subject_type, subject_id, details::text AS details
                FROM audit_event WHERE tenant_id = :t AND (CAST(:a AS text) IS NULL OR action = :a)
                ORDER BY occurred_at DESC, id DESC LIMIT :limit""")
                .param("t", tenantId).param("a", action).param("limit", Math.min(Math.max(limit, 1), 1000))
                .query((rs, n) -> new Entry(rs.getLong("id"), rs.getObject("tenant_id", UUID.class),
                        rs.getTimestamp("occurred_at").toInstant(), rs.getString("actor"), rs.getString("action"),
                        rs.getString("subject_type"), rs.getString("subject_id"),
                        json.readValue(rs.getString("details"), new TypeReference<Map<String, Object>>() { })))
                .list();
    }
}
