package com.teambrain.documents.graph;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Documents (and their indexed text) for knowledge-graph extraction. */
@Component
public class GraphSource {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    GraphSource(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Pending(UUID documentId, UUID tenantId, long version, boolean deleted) {
    }

    /**
     * Documents whose graph facts are out of date: indexed at a version (or with an extractor) the
     * graph hasn't seen, failed ones that may be retried, and deleted ones that still have facts.
     * "Indexed" means the index has nothing newer to do for the document ({@code indexed_version =
     * target_version}); a permission-only version bump leaves the text as indexed, and must not stop
     * the graph from (re)processing it. Documents that name their project in metadata go first, so
     * the project names they introduce are known when other documents mention them.
     */
    public List<Pending> pending(String extractorVersion, int maxAttempts, int limit) {
        return jdbc.sql("SELECT d.id, d.tenant_id, d.source_version, d.deleted_at IS NOT NULL AS deleted" + PENDING + """
                ORDER BY (d.metadata ?? 'project') DESC, d.source_updated_at NULLS LAST
                LIMIT :limit""")
                .param("v", extractorVersion).param("max", maxAttempts).param("limit", limit).param("t", null)
                .query((rs, n) -> new Pending(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3),
                        rs.getBoolean(4)))
                .list();
    }

    /** How many of a tenant's documents are waiting (live ones only). */
    public long pendingCount(UUID tenantId, String extractorVersion, int maxAttempts) {
        return jdbc.sql("SELECT count(*)" + PENDING + " AND d.deleted_at IS NULL")
                .param("v", extractorVersion).param("max", maxAttempts).param("t", tenantId)
                .query(Long.class).single();
    }

    private static final String PENDING = """
             FROM document d
            LEFT JOIN graph_document_state g ON g.document_id = d.id
            LEFT JOIN document_index i ON i.document_id = d.id
            WHERE (CAST(:t AS uuid) IS NULL OR d.tenant_id = :t)
              AND (g.document_id IS NULL OR g.next_attempt_at <= now()) AND (
                (d.deleted_at IS NULL AND i.status = 'indexed' AND i.indexed_version = i.target_version AND (
                    g.document_id IS NULL
                    OR (g.status <> 'failed' AND (g.processed_version < d.source_version
                        OR g.extractor_version <> :v OR g.status = 'deleted'))
                    OR (g.status = 'failed' AND (g.attempts < :max OR g.processed_version < d.source_version))))
                OR (d.deleted_at IS NOT NULL AND g.document_id IS NOT NULL AND g.status <> 'deleted'))
            """;

    public record GraphDocument(UUID id, UUID tenantId, long version, String title, String source, String docType,
            Map<String, Object> metadata, Instant updatedAt) {
    }

    public Optional<GraphDocument> find(UUID tenantId, UUID documentId) {
        return jdbc.sql("""
                SELECT id, tenant_id, source_version, title, source, doc_type, metadata::text, source_updated_at
                FROM document WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL""")
                .params(tenantId, documentId)
                .query((rs, n) -> new GraphDocument(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6),
                        json.readValue(rs.getString(7), new TypeReference<Map<String, Object>>() { }),
                        rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toInstant()))
                .optional();
    }

    public record Passage(int ordinal, String heading, String content) {
    }

    /** The document's text as indexed, in order. */
    public List<Passage> passages(UUID tenantId, UUID documentId) {
        return jdbc.sql("SELECT ordinal, heading, content FROM chunk WHERE tenant_id = ? AND document_id = ? ORDER BY ordinal")
                .params(tenantId, documentId)
                .query((rs, n) -> new Passage(rs.getInt(1), rs.getString(2), rs.getString(3)))
                .list();
    }
}
