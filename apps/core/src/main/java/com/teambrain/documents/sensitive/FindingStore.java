package com.teambrain.documents.sensitive;

import java.sql.Array;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sensitive-data findings per document: the latest scan's version and what it found (types,
 * counts, passage numbers; never the matched values). A report replaces the document's findings as
 * a whole, and only if it isn't older than the stored scan, so a redelivered report is harmless.
 */
@Component
public class FindingStore {

    private final JdbcClient jdbc;

    FindingStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** {@code count}: distinct matched values; {@code passages}: chunk ordinals it was found in. */
    public record Finding(String type, String category, String severity, int count, List<Integer> passages,
            boolean inTitle) {
    }

    public enum Outcome {
        STORED,
        /** A scan of a newer version is already stored: nothing changed. */
        STALE,
        /** Unknown in this tenant, or deleted. */
        NOT_FOUND,
        /** The document has no such version yet. */
        UNKNOWN_VERSION
    }

    @Transactional
    public Outcome replace(UUID tenantId, UUID documentId, long version, String scanner, List<Finding> findings,
            Instant scannedAt) {
        // FOR SHARE: a deletion waits for this report, and its listener then removes what we wrote
        var current = jdbc.sql("""
                SELECT source_version FROM document WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL FOR SHARE""")
                .params(tenantId, documentId).query(Long.class).optional();
        if (current.isEmpty()) {
            return Outcome.NOT_FOUND;
        }
        if (version > current.get()) {
            return Outcome.UNKNOWN_VERSION;
        }
        // the same version again replaces (a re-scan with new detectors); an older one changes nothing
        boolean stored = jdbc.sql("""
                INSERT INTO sensitive_scan (document_id, tenant_id, source_version, scanner, scanned_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (document_id, tenant_id) DO UPDATE SET source_version = EXCLUDED.source_version,
                    scanner = EXCLUDED.scanner, scanned_at = EXCLUDED.scanned_at
                WHERE sensitive_scan.source_version <= EXCLUDED.source_version
                RETURNING document_id""")
                .params(documentId, tenantId, version, scanner, Timestamp.from(scannedAt))
                .query(UUID.class).optional().isPresent();
        if (!stored) {
            return Outcome.STALE;
        }
        jdbc.sql("DELETE FROM sensitive_finding WHERE tenant_id = ? AND document_id = ?").params(tenantId, documentId)
                .update();
        for (Finding f : findings) {
            jdbc.sql("""
                    INSERT INTO sensitive_finding (document_id, tenant_id, finding_type, category, severity, match_count,
                        passages, in_title)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(documentId, tenantId, f.type(), f.category(), f.severity(), f.count(),
                            f.passages().toArray(Integer[]::new), f.inTitle())
                    .update();
        }
        return Outcome.STORED;
    }

    /** Removes a document's scan and findings (the document was deleted). */
    public int delete(UUID tenantId, UUID documentId) {
        return jdbc.sql("DELETE FROM sensitive_scan WHERE tenant_id = ? AND document_id = ?").params(tenantId, documentId)
                .update();
    }

    public record DocumentFindings(UUID documentId, String source, long scannedVersion, long currentVersion,
            Instant scannedAt, List<Finding> findings) {
    }

    /**
     * Live documents of a tenant with at least one finding: high severity first, then by how much
     * was found, newest scans first. Deleted documents never show, even before their findings go.
     */
    public List<DocumentFindings> withFindings(UUID tenantId, int limit) {
        record Row(UUID documentId, String source, long scanned, long current, Instant at, Finding finding) {
        }
        var rows = jdbc.sql("""
                WITH docs AS (
                    SELECT s.document_id, d.source, s.source_version, d.source_version AS current_version, s.scanned_at,
                           max(CASE f.severity WHEN 'high' THEN 3 WHEN 'medium' THEN 2 ELSE 1 END) AS rank,
                           sum(f.match_count) AS total
                    FROM sensitive_scan s
                    JOIN document d ON d.id = s.document_id AND d.tenant_id = s.tenant_id AND d.deleted_at IS NULL
                    JOIN sensitive_finding f ON f.document_id = s.document_id AND f.tenant_id = s.tenant_id
                    WHERE s.tenant_id = :t
                    GROUP BY s.document_id, d.source, s.source_version, d.source_version, s.scanned_at
                    ORDER BY rank DESC, total DESC, s.scanned_at DESC, s.document_id
                    LIMIT :limit)
                SELECT docs.document_id, docs.source, docs.source_version, docs.current_version, docs.scanned_at,
                       f.finding_type, f.category, f.severity, f.match_count, f.passages, f.in_title
                FROM docs JOIN sensitive_finding f ON f.document_id = docs.document_id AND f.tenant_id = :t
                ORDER BY docs.rank DESC, docs.total DESC, docs.scanned_at DESC, docs.document_id,
                         CASE f.severity WHEN 'high' THEN 3 WHEN 'medium' THEN 2 ELSE 1 END DESC, f.finding_type""")
                .param("t", tenantId).param("limit", limit)
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getLong(4),
                        rs.getTimestamp(5).toInstant(),
                        new Finding(rs.getString(6), rs.getString(7), rs.getString(8), rs.getInt(9), ints(rs.getArray(10)),
                                rs.getBoolean(11))))
                .list();
        var out = new LinkedHashMap<UUID, DocumentFindings>();
        for (Row r : rows) {
            out.computeIfAbsent(r.documentId(), id -> new DocumentFindings(id, r.source(), r.scanned(), r.current(),
                    r.at(), new ArrayList<>())).findings().add(r.finding());
        }
        return out.values().stream()
                .map(d -> new DocumentFindings(d.documentId(), d.source(), d.scannedVersion(), d.currentVersion(),
                        d.scannedAt(), List.copyOf(d.findings())))
                .toList();
    }

    public record Totals(long scannedDocuments, long documentsWithFindings, Instant lastScannedAt) {
    }

    public Totals totals(UUID tenantId) {
        return jdbc.sql("""
                SELECT count(*),
                       count(*) FILTER (WHERE EXISTS (SELECT 1 FROM sensitive_finding f
                           WHERE f.document_id = s.document_id AND f.tenant_id = s.tenant_id)),
                       max(s.scanned_at)
                FROM sensitive_scan s
                JOIN document d ON d.id = s.document_id AND d.tenant_id = s.tenant_id AND d.deleted_at IS NULL
                WHERE s.tenant_id = ?""")
                .param(tenantId)
                .query((rs, n) -> new Totals(rs.getLong(1), rs.getLong(2),
                        rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant()))
                .single();
    }

    private static List<Integer> ints(Array array) throws SQLException {
        return array == null ? List.of() : List.of((Integer[]) array.getArray());
    }
}
