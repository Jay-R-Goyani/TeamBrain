package com.teambrain.documents.indexing;

import com.teambrain.documents.internal.ObjectStore;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Reads a document and its raw content for indexing. */
@Component
public class IndexingSource {

    private final JdbcClient jdbc;
    private final ObjectStore objects;

    IndexingSource(JdbcClient jdbc, ObjectStore objects) {
        this.jdbc = jdbc;
        this.objects = objects;
    }

    public record SourceDocument(UUID id, UUID tenantId, long version, boolean deleted, String title,
            String contentType, long contentLength, String objectKey) {
    }

    public Optional<SourceDocument> find(UUID tenantId, UUID documentId) {
        return jdbc.sql("""
                SELECT id, tenant_id, source_version, deleted_at IS NOT NULL AS deleted, title, content_type,
                       coalesce(content_length, 0) AS content_length, object_key
                FROM document WHERE tenant_id = ? AND id = ?""")
                .params(tenantId, documentId)
                .query((rs, n) -> new SourceDocument(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                        rs.getLong("source_version"), rs.getBoolean("deleted"), rs.getString("title"),
                        rs.getString("content_type"), rs.getLong("content_length"), rs.getString("object_key")))
                .optional();
    }

    /** The stored bytes. Callers check {@link SourceDocument#contentLength()} against their limit first. */
    public byte[] content(SourceDocument doc) {
        return objects.get(doc.objectKey());
    }
}
