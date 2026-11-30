package com.teambrain.documents.internal;

import com.teambrain.documents.DocumentDeletion;
import com.teambrain.documents.DocumentWrite;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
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
            String docType, Map<String, Object> metadata, boolean deleted, String permissionState,
            Instant aclObservedAt, boolean deletedUnversioned) {

        /**
         * Whether {@code doc}'s content may replace what's stored: a strictly newer version, or the
         * stored version (or newer) of a document deleted without a version of its own (a sweep,
         * connector removal, the late check), which the source listing it again brings back.
         */
        public boolean acceptsContent(DocumentWrite doc) {
            return doc.version() > version || (deleted && deletedUnversioned && doc.version() >= version);
        }

        public boolean sameAs(DocumentWrite doc, String hash) {
            return !deleted
                    && Objects.equals(contentHash, hash)
                    && !permissionsDifferFrom(doc)
                    && Objects.equals(title, doc.title())
                    && Objects.equals(url, doc.url())
                    && Objects.equals(docType, doc.docType())
                    && metadata.equals(doc.metadata());
        }

        public boolean permissionsDifferFrom(DocumentWrite doc) {
            return !deleted && (!acl.equals(doc.acl().principals()) || !permissionState.equals(doc.permissionState()));
        }

        public boolean observedBefore(Instant observed) {
            return aclObservedAt == null || aclObservedAt.isBefore(observed);
        }

        /** Whether {@code doc} grants nobody that the stored ACL doesn't: always safe to apply. */
        public boolean narrowedBy(DocumentWrite doc) {
            return !doc.permissionsComplete() || acl.containsAll(doc.acl().principals());
        }
    }

    public StoredState find(UUID tenantId, String source, String externalId, boolean forUpdate) {
        return jdbc.sql("""
                SELECT id, source_version, content_hash, acl::text AS acl, title, url, doc_type,
                       metadata::text AS metadata, deleted_at IS NOT NULL AS deleted, permission_state,
                       acl_observed_at, deleted_unversioned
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
                        rs.getBoolean("deleted"),
                        rs.getString("permission_state"),
                        rs.getTimestamp("acl_observed_at") == null ? null
                                : rs.getTimestamp("acl_observed_at").toInstant(),
                        rs.getBoolean("deleted_unversioned")))
                .optional()
                .orElse(null);
    }

    /** Returns the new id, or null if a row with this identity appeared concurrently. */
    public UUID insert(DocumentWrite doc, String hash, String objectKey, Instant observed) {
        var p = params(doc, hash, objectKey);
        p.put("observed", Timestamp.from(observed));
        return jdbc.sql("""
                INSERT INTO document (tenant_id, connector_id, source, external_id, source_version, content_hash,
                    title, url, doc_type, metadata, acl, object_key, content_type, content_length, source_updated_at,
                    permission_state, permission_note, acl_observed_at)
                VALUES (:tenant, :connector, :source, :external, :version, :hash, :title, :url, :type,
                    :metadata::jsonb, :acl::jsonb, :key, :ctype, :length, :sourceUpdated,
                    :permState, :permNote, :observed)
                ON CONFLICT (tenant_id, source, external_id) DO NOTHING
                RETURNING id
                """)
                .paramSource(p)
                .query(UUID.class)
                .optional()
                .orElse(null);
    }

    public void update(UUID id, DocumentWrite doc, String hash, String objectKey, Instant observed) {
        var p = params(doc, hash, objectKey);
        p.put("id", id);
        p.put("observed", Timestamp.from(observed));
        jdbc.sql("""
                UPDATE document SET connector_id = :connector, source_version = :version, content_hash = :hash,
                    title = :title, url = :url, doc_type = :type, metadata = :metadata::jsonb, acl = :acl::jsonb,
                    object_key = :key, content_type = :ctype, content_length = :length,
                    source_updated_at = :sourceUpdated, deleted_at = NULL, deleted_unversioned = false,
                    updated_at = now(), permission_state = :permState, permission_note = :permNote,
                    acl_observed_at = GREATEST(acl_observed_at, :observed)
                WHERE id = :id AND (source_version < :version
                    OR (deleted_at IS NOT NULL AND deleted_unversioned AND source_version <= :version))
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

    public void updatePermissions(UUID id, DocumentWrite doc, Instant observed) {
        jdbc.sql("""
                UPDATE document SET acl = :acl::jsonb, permission_state = :permState, permission_note = :permNote,
                    acl_observed_at = GREATEST(acl_observed_at, :observed), updated_at = now()
                WHERE id = :id
                """)
                .param("id", id)
                .param("acl", json.writeValueAsString(doc.acl().principals()))
                .param("permState", doc.permissionState())
                .param("permNote", doc.permissionNote())
                .param("observed", Timestamp.from(observed))
                .update();
    }

    public record PermissionRow(UUID id, UUID connectorId, String source, String externalId, long version,
            boolean deleted, List<String> acl, String permissionState, Instant aclObservedAt) {
    }

    public PermissionRow lockPermissions(UUID tenantId, UUID id) {
        return jdbc.sql("""
                SELECT id, connector_id, source, external_id, source_version, deleted_at IS NOT NULL AS deleted,
                       acl::text AS acl, permission_state, acl_observed_at
                FROM document WHERE tenant_id = ? AND id = ? FOR UPDATE
                """)
                .params(tenantId, id)
                .query((rs, n) -> new PermissionRow(rs.getObject("id", UUID.class),
                        rs.getObject("connector_id", UUID.class), rs.getString("source"), rs.getString("external_id"),
                        rs.getLong("source_version"), rs.getBoolean("deleted"),
                        json.readValue(rs.getString("acl"), new TypeReference<List<String>>() { }),
                        rs.getString("permission_state"),
                        rs.getTimestamp("acl_observed_at") == null ? null : rs.getTimestamp("acl_observed_at").toInstant()))
                .optional()
                .orElse(null);
    }

    /** One statement, so the ACL and its state never change separately. */
    public void setPermissions(UUID id, List<String> acl, String state, String note, Instant observed) {
        jdbc.sql("""
                UPDATE document SET acl = :acl::jsonb, permission_state = :state, permission_note = :note,
                    acl_observed_at = :observed,
                    updated_at = CASE WHEN acl = :acl::jsonb AND permission_state = :state THEN updated_at ELSE now() END
                WHERE id = :id
                """)
                .param("id", id).param("acl", json.writeValueAsString(acl)).param("state", state).param("note", note)
                .param("observed", Timestamp.from(observed))
                .update();
    }

    public void markSeen(UUID tenantId, String source, List<String> externalIds, UUID runId) {
        jdbc.sql("""
                UPDATE document SET last_seen_run = :run
                WHERE tenant_id = :t AND source = :s AND external_id IN (:ids)
                """).param("run", runId).param("t", tenantId).param("s", source).param("ids", externalIds).update();
    }

    public List<String> unseen(UUID tenantId, String source, UUID runId, String prefix, Instant notBefore) {
        return jdbc.sql("""
                SELECT external_id FROM document
                WHERE tenant_id = :t AND source = :s AND deleted_at IS NULL
                  AND last_seen_run IS DISTINCT FROM :run
                  AND starts_with(external_id, :prefix)
                  AND (CAST(:notBefore AS timestamptz) IS NULL OR source_updated_at >= :notBefore)
                ORDER BY external_id
                """)
                .param("t", tenantId).param("s", source).param("run", runId).param("prefix", prefix)
                .param("notBefore", notBefore == null ? null : Timestamp.from(notBefore))
                .query(String.class).list();
    }

    /**
     * Tombstones a live document. {@code unversioned}: the source didn't say at which version, so
     * the stored version is kept and a later write of that version may bring the document back.
     */
    public void markDeleted(UUID id, long version, UUID connectorId, boolean unversioned) {
        jdbc.sql("""
                UPDATE document SET deleted_at = now(), source_version = :version, deleted_unversioned = :unversioned,
                    connector_id = COALESCE(:connector, connector_id), updated_at = now()
                WHERE id = :id AND source_version <= :version
                """)
                .param("id", id)
                .param("version", version)
                .param("unversioned", unversioned)
                .param("connector", connectorId)
                .update();
    }

    /** A versioned deletion of an already deleted document: from now on it rejects versions up to {@code version}. */
    public void confirmTombstone(UUID id, long version) {
        jdbc.sql("""
                UPDATE document SET source_version = GREATEST(source_version, :version), deleted_unversioned = false
                WHERE id = :id AND deleted_at IS NOT NULL
                """)
                .param("id", id)
                .param("version", version)
                .update();
    }

    public void insertTombstone(DocumentDeletion d, long version, boolean unversioned) {
        jdbc.sql("""
                INSERT INTO document (tenant_id, connector_id, source, external_id, source_version, acl, deleted_at,
                    deleted_unversioned)
                VALUES (?, ?, ?, ?, ?, '[]'::jsonb, now(), ?)
                ON CONFLICT (tenant_id, source, external_id) DO NOTHING
                """)
                .params(d.tenantId(), d.connectorId(), d.source(), d.externalId(), version, unversioned)
                .update();
    }

    private HashMap<String, Object> params(DocumentWrite doc, String hash, String objectKey) {
        var p = new HashMap<String, Object>();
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
        p.put("permState", doc.permissionState());
        p.put("permNote", doc.permissionNote());
        return p;
    }
}
