package com.teambrain.indexing.internal;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** document_index: one row per document, the pipeline's to-do list and status board. */
@Repository
public class IndexStateRepository {

    private final JdbcClient jdbc;

    IndexStateRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Job(UUID documentId, UUID tenantId, long targetVersion, int attempts) {
    }

    /** Queue (or re-queue) a document; a newer version always wins over an older request. */
    public void enqueue(UUID tenantId, UUID documentId, long version) {
        jdbc.sql("""
                INSERT INTO document_index (document_id, tenant_id, status, target_version)
                VALUES (?, ?, 'pending', ?)
                ON CONFLICT (document_id) DO UPDATE SET
                    status = 'pending', attempts = 0, next_attempt_at = now(), last_error = NULL,
                    target_version = GREATEST(document_index.target_version, EXCLUDED.target_version),
                    queued_at = now(), updated_at = now()
                WHERE document_index.indexed_version IS DISTINCT FROM EXCLUDED.target_version
                   OR document_index.status IN ('failed', 'deleted')
                """).params(documentId, tenantId, version).update();
    }

    /**
     * Puts every live document of a tenant (null = all) back in the queue, including ones already
     * indexed at their current version: used after chunking or extraction changes. Documents being
     * processed right now are left alone. Returns how many were queued.
     */
    public int reindex(UUID tenantId) {
        int missing = jdbc.sql("""
                INSERT INTO document_index (document_id, tenant_id, status, target_version)
                SELECT d.id, d.tenant_id, 'pending', d.source_version FROM document d
                WHERE d.deleted_at IS NULL AND (CAST(:t AS uuid) IS NULL OR d.tenant_id = :t)
                ON CONFLICT (document_id) DO NOTHING""").param("t", tenantId).update();
        int requeued = jdbc.sql("""
                UPDATE document_index i SET status = 'pending', attempts = 0, next_attempt_at = now(), last_error = NULL,
                    target_version = d.source_version, queued_at = now(), updated_at = now()
                FROM document d
                WHERE d.id = i.document_id AND d.deleted_at IS NULL AND i.status IN ('indexed', 'failed')
                  AND (CAST(:t AS uuid) IS NULL OR i.tenant_id = :t)""").param("t", tenantId).update();
        return missing + requeued;
    }

    /**
     * Live documents the index lost track of: never queued (stored before indexing existed, or a
     * lost event), indexed or failed at an older version than the document has now (a lost
     * UPDATED, or a version bump without new content), or marked deleted although the document is
     * live again (a revived tombstone whose DELETED listener ran late). Indexing a document records
     * the version it read, so a document caught here once isn't caught again until it changes.
     * Jobs pending or in progress are left alone.
     */
    public int enqueueMissing() {
        int missing = jdbc.sql("""
                INSERT INTO document_index (document_id, tenant_id, status, target_version)
                SELECT d.id, d.tenant_id, 'pending', d.source_version FROM document d
                WHERE d.deleted_at IS NULL AND NOT EXISTS (SELECT 1 FROM document_index i WHERE i.document_id = d.id)
                ON CONFLICT (document_id) DO NOTHING""").update();
        int behind = jdbc.sql("""
                UPDATE document_index i SET status = 'pending', attempts = 0, next_attempt_at = now(), last_error = NULL,
                    target_version = d.source_version, queued_at = now(), updated_at = now()
                FROM document d
                WHERE d.id = i.document_id AND d.tenant_id = i.tenant_id AND d.deleted_at IS NULL AND (
                    i.status = 'deleted'
                    OR (i.status = 'indexed' AND i.indexed_version IS DISTINCT FROM d.source_version)
                    OR (i.status = 'failed' AND i.target_version < d.source_version))""").update();
        return missing + behind;
    }

    public void markDeleted(UUID tenantId, UUID documentId) {
        jdbc.sql("""
                INSERT INTO document_index (document_id, tenant_id, status, target_version, chunk_count)
                VALUES (?, ?, 'deleted', 0, 0)
                ON CONFLICT (document_id) DO UPDATE SET status = 'deleted', chunk_count = 0, last_error = NULL,
                    locked_until = NULL, updated_at = now()
                """).params(documentId, tenantId).update();
    }

    /** Claims due jobs; SKIP LOCKED lets several workers (or instances) share the queue. */
    public List<Job> claim(int limit, Duration lock, int maxAttempts) {
        // a job whose worker died or hung on its last attempt is parked instead of retried forever
        jdbc.sql("""
                UPDATE document_index SET status = 'failed', locked_until = NULL, updated_at = now(),
                    last_error = 'abandoned: the worker did not finish within the lock timeout'
                WHERE status = 'processing' AND locked_until < now() AND attempts >= ?""").param(maxAttempts).update();
        return jdbc.sql("""
                UPDATE document_index SET status = 'processing', attempts = attempts + 1, started_at = now(),
                    locked_until = now() + make_interval(secs => :lock), updated_at = now()
                WHERE document_id IN (
                    SELECT document_id FROM document_index
                    WHERE (status = 'pending' AND next_attempt_at <= now())
                       OR (status = 'processing' AND locked_until < now())
                    ORDER BY next_attempt_at LIMIT :limit FOR UPDATE SKIP LOCKED)
                RETURNING document_id, tenant_id, target_version, attempts
                """).param("lock", (double) lock.toSeconds()).param("limit", limit)
                .query((rs, n) -> new Job(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3),
                        rs.getInt(4)))
                .list();
    }

    public void indexed(UUID documentId, long version, int chunks, int textLength, String extractor, String note) {
        jdbc.sql("""
                UPDATE document_index SET indexed_version = :v, chunk_count = :chunks, text_length = :len,
                    extractor = :extractor, last_error = :note, locked_until = NULL, indexed_at = now(), updated_at = now(),
                    -- a newer version queued while we worked: do it next instead of declaring victory
                    status = CASE WHEN target_version > :v THEN 'pending' ELSE 'indexed' END,
                    attempts = CASE WHEN target_version > :v THEN 0 ELSE attempts END
                WHERE document_id = :doc""")
                .param("v", version).param("chunks", chunks).param("len", textLength).param("extractor", extractor)
                .param("note", note).param("doc", documentId).update();
    }

    /** Back to the queue at {@code next}, or parked as failed after the last attempt. */
    public void failed(UUID documentId, String error, boolean giveUp, Instant next) {
        jdbc.sql("""
                UPDATE document_index SET status = ?, last_error = ?, next_attempt_at = ?, locked_until = NULL,
                    updated_at = now()
                WHERE document_id = ?""")
                .params(giveUp ? "failed" : "pending", truncate(error), Timestamp.from(next), documentId).update();
    }

    /** The document changed while we worked: go again right away without counting an attempt. */
    public void requeue(UUID documentId) {
        jdbc.sql("""
                UPDATE document_index SET status = 'pending', attempts = greatest(attempts - 1, 0),
                    next_attempt_at = now(), locked_until = NULL, updated_at = now()
                WHERE document_id = ?""").param(documentId).update();
    }

    /** Puts failed documents (of one tenant, or all) back in the queue. */
    public int retryFailed(UUID tenantId) {
        return jdbc.sql("""
                UPDATE document_index SET status = 'pending', attempts = 0, next_attempt_at = now(), updated_at = now()
                WHERE status = 'failed' AND (CAST(:t AS uuid) IS NULL OR tenant_id = :t)""")
                .param("t", tenantId).update();
    }

    public Map<String, Long> counts(UUID tenantId) {
        var out = new TreeMap<String, Long>();
        jdbc.sql("""
                SELECT status, count(*) FROM document_index WHERE (CAST(:t AS uuid) IS NULL OR tenant_id = :t)
                GROUP BY status""").param("t", tenantId)
                .query(rs -> {
                    out.put(rs.getString(1), rs.getLong(2));
                });
        return out;
    }

    /** Indexing states per connector of a tenant: connector id → status → documents. */
    public Map<UUID, Map<String, Long>> countsByConnector(UUID tenantId) {
        var out = new HashMap<UUID, Map<String, Long>>();
        jdbc.sql("""
                SELECT d.connector_id, i.status, count(*) FROM document_index i
                JOIN document d ON d.id = i.document_id AND d.tenant_id = i.tenant_id
                WHERE i.tenant_id = ? AND d.connector_id IS NOT NULL GROUP BY 1, 2""").param(tenantId)
                .query(rs -> {
                    out.computeIfAbsent(rs.getObject(1, UUID.class), k -> new TreeMap<>()).put(rs.getString(2), rs.getLong(3));
                });
        return out;
    }

    public record Failure(UUID documentId, int attempts, String error, Instant updatedAt) {
    }

    public List<Failure> failures(UUID tenantId, int limit) {
        return jdbc.sql("""
                SELECT document_id, attempts, last_error, updated_at FROM document_index
                WHERE status = 'failed' AND tenant_id = ? ORDER BY updated_at DESC LIMIT ?""")
                .params(tenantId, limit)
                .query((rs, n) -> new Failure(rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3),
                        rs.getTimestamp(4).toInstant()))
                .list();
    }

    /** Seconds since the oldest due job was queued (queue lag), 0 when nothing waits. */
    public double lagSeconds(UUID tenantId) {
        return jdbc.sql("""
                SELECT coalesce(EXTRACT(EPOCH FROM now() - min(queued_at)), 0)::float8 FROM document_index
                WHERE status = 'pending' AND next_attempt_at <= now() AND (CAST(:t AS uuid) IS NULL OR tenant_id = :t)""")
                .param("t", tenantId).query(Double.class).single();
    }

    static String truncate(String s) {
        return s == null ? null : s.length() > 500 ? s.substring(0, 497) + "..." : s;
    }
}
