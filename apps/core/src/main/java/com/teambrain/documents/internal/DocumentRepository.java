package com.teambrain.documents.internal;

import com.teambrain.documents.DocumentDeletion;
import com.teambrain.documents.DocumentWrite;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class DocumentRepository {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    DocumentRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** What we compare against to decide whether a write changes anything. */
    public record StoredState(UUID id, long version, String contentHash, List<String> acl, String title, String url,
            String docType, Map<String, Object> metadata, boolean deleted) {

        public boolean sameAs(DocumentWrite doc, String hash) {
            return !deleted
                    && Objects.equals(contentHash, hash)
                    && acl.equals(doc.acl().principals())
                    && Objects.equals(title, doc.title())
                    && Objects.equals(url, doc.url())
                    && Objects.equals(docType, doc.docType())
                    && metadata.equals(doc.metadata());
        }
    }

    public StoredState find(UUID tenantId, String source, String externalId, boolean forUpdate) {
        return jdbc.sql("""
                SELECT id, source_version, content_hash, acl::text AS acl, title, url, doc_type,
                       metadata::text AS metadata, deleted_at IS NOT NULL AS deleted
                FROM document WHERE tenant_id = ? AND source = ? AND external_id = ?
                """ + (forUpdate ? " FOR UPDATE" : ""))
                .params(tenantId, source, externalId)
                .query((rs, n) -> new StoredState(
                        rs.getObject("id", UUID.class),
                        rs.getLong("source_version"),
                        rs.getString("content_hash"),
                        json.readValue(rs.getString("acl"), new TypeReference<List<String>>() { }),
                        rs.getString("title"),
                        rs.getString("url"),
                        rs.getString("doc_type"),
                        json.readValue(rs.getString("metadata"), new TypeReference<Map<String, Object>>() { }),
                        rs.getBoolean("deleted")))
                .optional()
                .orElse(null);
    }

    /** Returns the new id, or null if a row with this identity appeared concurrently. */
    public UUID insert(DocumentWrite doc, String hash, String objectKey) {
        return jdbc.sql("""
                INSERT INTO document (tenant_id, connector_id, source, external_id, source_version, content_hash,
                    title, url, doc_type, metadata, acl, object_key, content_type, content_length, source_updated_at)
                VALUES (:tenant, :connector, :source, :external, :version, :hash, :title, :url, :type,
                    :metadata::jsonb, :acl::jsonb, :key, :ctype, :length, :sourceUpdated)
                ON CONFLICT (tenant_id, source, external_id) DO NOTHING
                RETURNING id
                """)
                .paramSource(params(doc, hash, objectKey))
                .query(UUID.class)
                .optional()
                .orElse(null);
    }

    public void update(UUID id, DocumentWrite doc, String hash, String objectKey) {
        var p = params(doc, hash, objectKey);
        p.put("id", id);
        jdbc.sql("""
                UPDATE document SET connector_id = :connector, source_version = :version, content_hash = :hash,
                    title = :title, url = :url, doc_type = :type, metadata = :metadata::jsonb, acl = :acl::jsonb,
                    object_key = :key, content_type = :ctype, content_length = :length,
                    source_updated_at = :sourceUpdated, deleted_at = NULL, updated_at = now()
                WHERE id = :id AND source_version < :version
                """)
                .paramSource(p)
                .update();
    }

    /** Records a newer version without changing anything else. False if the stored version is already >=. */
    public boolean bumpVersion(UUID id, long version, Instant sourceUpdatedAt) {
        return jdbc.sql("""
                UPDATE document SET source_version = :version,
                    source_updated_at = COALESCE(:sourceUpdated, source_updated_at)
                WHERE id = :id AND source_version < :version
                """)
                .param("id", id)
                .param("version", version)
                .param("sourceUpdated", sourceUpdatedAt == null ? null : Timestamp.from(sourceUpdatedAt))
                .update() == 1;
    }

    public void markDeleted(UUID id, long version, UUID connectorId) {
        jdbc.sql("""
                UPDATE document SET deleted_at = now(), source_version = :version,
                    connector_id = COALESCE(:connector, connector_id), updated_at = now()
                WHERE id = :id AND source_version < :version
                """)
                .param("id", id)
                .param("version", version)
                .param("connector", connectorId)
                .update();
    }

    public void insertTombstone(DocumentDeletion d) {
        jdbc.sql("""
                INSERT INTO document (tenant_id, connector_id, source, external_id, source_version, acl, deleted_at)
                VALUES (?, ?, ?, ?, ?, '[]'::jsonb, now())
                ON CONFLICT (tenant_id, source, external_id) DO NOTHING
                """)
                .params(d.tenantId(), d.connectorId(), d.source(), d.externalId(), d.version())
                .update();
    }

    private java.util.HashMap<String, Object> params(DocumentWrite doc, String hash, String objectKey) {
        var p = new java.util.HashMap<String, Object>();
        p.put("tenant", doc.tenantId());
        p.put("connector", doc.connectorId());
        p.put("source", doc.source());
        p.put("external", doc.externalId());
        p.put("version", doc.version());
        p.put("hash", hash);
        p.put("title", doc.title());
        p.put("url", doc.url());
        p.put("type", doc.docType());
        p.put("metadata", json.writeValueAsString(doc.metadata()));
        p.put("acl", json.writeValueAsString(doc.acl().principals()));
        p.put("key", objectKey);
        p.put("ctype", doc.contentType());
        p.put("length", (long) doc.content().length);
        p.put("sourceUpdated", doc.sourceUpdatedAt() == null ? null : Timestamp.from(doc.sourceUpdatedAt()));
        return p;
    }
}
