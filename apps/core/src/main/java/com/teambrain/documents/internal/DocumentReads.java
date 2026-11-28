package com.teambrain.documents.internal;

import com.teambrain.documents.DocumentPermissions;
import com.teambrain.documents.VisibleDocument;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Read queries behind DocumentAccess. Every query is scoped by tenant. */
@Repository
public class DocumentReads {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    DocumentReads(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * Live, readable documents of one tenant whose ACL contains any of {@code principals}. The
     * ACL test is done by PostgreSQL ({@code ?|}, served by the partial GIN index), never in Java.
     * It's written {@code ??|} because JDBC would read a lone {@code ?} as a parameter.
     */
    public List<VisibleDocument> visible(UUID tenantId, List<String> principals, String titleFilter, int limit) {
        return jdbc.sql("""
                SELECT id, source, external_id, title, url, doc_type, source_updated_at FROM document
                WHERE tenant_id = :t AND deleted_at IS NULL AND permission_state = 'complete'
                  AND acl ??| CAST(:principals AS text[])
                  AND (CAST(:title AS text) IS NULL OR title ILIKE :title ESCAPE '\\')
                ORDER BY title, id
                LIMIT :limit
                """)
                .param("t", tenantId)
                .param("principals", principals.toArray(String[]::new))
                .param("title", titleFilter == null || titleFilter.isBlank() ? null : "%" + escape(titleFilter.strip()) + "%")
                .param("limit", limit)
                .query((rs, n) -> new VisibleDocument(rs.getObject("id", UUID.class), rs.getString("source"),
                        rs.getString("external_id"), rs.getString("title"), rs.getString("url"),
                        rs.getString("doc_type"), instant(rs, "source_updated_at")))
                .list();
    }

    /** Permission facts of a document in this tenant (empty if it doesn't exist there). */
    public Optional<DocumentPermissions> permissions(UUID tenantId, UUID documentId) {
        return jdbc.sql("""
                SELECT d.id, d.tenant_id, t.slug, d.connector_id, d.source, d.external_id, d.deleted_at IS NOT NULL AS deleted,
                       d.permission_state, d.permission_note, d.acl::text AS acl, d.acl_observed_at,
                       c.permissions_synced_at
                FROM document d JOIN tenant t ON t.id = d.tenant_id
                LEFT JOIN sync_cursor c ON c.connector_id = d.connector_id
                WHERE d.tenant_id = ? AND d.id = ?
                """)
                .params(tenantId, documentId)
                .query((rs, n) -> {
                    Instant observed = instant(rs, "acl_observed_at");
                    Instant synced = instant(rs, "permissions_synced_at");
                    return new DocumentPermissions(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                            rs.getString("slug"), rs.getObject("connector_id", UUID.class), rs.getString("source"), rs.getString("external_id"),
                            rs.getBoolean("deleted"), rs.getString("permission_state"), rs.getString("permission_note"),
                            json.readValue(rs.getString("acl"), new TypeReference<List<String>>() { }), observed, synced,
                            latest(observed, synced));
                })
                .optional();
    }

    /** Only to tell "no such document" from "another tenant's document" in the security log. */
    public boolean existsInAnotherTenant(UUID tenantId, UUID documentId) {
        return jdbc.sql("SELECT count(*) FROM document WHERE id = ? AND tenant_id <> ?")
                .params(documentId, tenantId).query(Long.class).single() > 0;
    }

    private static Instant latest(Instant a, Instant b) {
        if (a == null) {
            return b;
        }
        return b == null || a.isAfter(b) ? a : b;
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }
}
