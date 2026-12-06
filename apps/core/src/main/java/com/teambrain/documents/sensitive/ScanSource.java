package com.teambrain.documents.sensitive;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * A document's text as indexed, for the sensitive-data scanner: the passages (chunks) search,
 * previews and answers are built from, so the scanner sees exactly what TeamBrain can show.
 * Indexing runs after the document is stored, so a just-changed document may not be readable yet.
 */
@Component
public class ScanSource {

    private final JdbcClient jdbc;

    ScanSource(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public enum Availability {
        /** Passages of {@code minVersion} or newer. */
        READY,
        /** Not indexed at that version yet: ask again later. */
        NOT_INDEXED_YET,
        /** Indexing gave up on that version: there is no text to scan. */
        INDEXING_FAILED,
        /** Unknown in this tenant, or deleted. */
        NOT_FOUND
    }

    public record Passage(int ordinal, String heading, String content) {
    }

    /** {@code version}: the document version the passages were cut from (READY only, else 0). */
    public record ScanText(Availability availability, long version, String title, List<Passage> passages) {

        static ScanText of(Availability availability) {
            return new ScanText(availability, 0, null, List.of());
        }
    }

    public ScanText text(UUID tenantId, UUID documentId, long minVersion) {
        record State(String title, String status, Long target) {
        }
        var state = jdbc.sql("""
                SELECT d.title, i.status, i.target_version FROM document d
                LEFT JOIN document_index i ON i.document_id = d.id AND i.tenant_id = d.tenant_id
                WHERE d.tenant_id = ? AND d.id = ? AND d.deleted_at IS NULL""")
                .params(tenantId, documentId)
                .query((rs, n) -> new State(rs.getString(1), rs.getString(2), rs.getObject(3, Long.class)))
                .optional();
        if (state.isEmpty()) {
            return ScanText.of(Availability.NOT_FOUND);
        }
        // one statement: chunks are replaced as a whole in one transaction, so these are all one version
        record Row(Passage passage, long version) {
        }
        var rows = jdbc.sql("""
                SELECT ordinal, heading, content, document_version FROM chunk
                WHERE tenant_id = ? AND document_id = ? ORDER BY ordinal""")
                .params(tenantId, documentId)
                .query((rs, n) -> new Row(new Passage(rs.getInt(1), rs.getString(2), rs.getString(3)), rs.getLong(4)))
                .list();
        if (!rows.isEmpty() && rows.getFirst().version() >= minVersion) {
            return new ScanText(Availability.READY, rows.getFirst().version(), state.get().title(),
                    rows.stream().map(Row::passage).toList());
        }
        var s = state.get();
        // failed at this version or a newer one: a retry by an admin re-indexes it, but no event says so
        if ("failed".equals(s.status()) && s.target() != null && s.target() >= minVersion) {
            return ScanText.of(Availability.INDEXING_FAILED);
        }
        return ScanText.of(Availability.NOT_INDEXED_YET);
    }
}
