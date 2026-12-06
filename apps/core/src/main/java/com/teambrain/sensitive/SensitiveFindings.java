package com.teambrain.sensitive;

import com.teambrain.documents.sensitive.FindingStore;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * What the sensitive-data scanner found in a workspace, for its admins. Ids, sources, types, counts
 * and passage numbers only: no titles (the caller adds those for documents the admin can read) and
 * never a matched value (core doesn't have them).
 */
@Service
public class SensitiveFindings {

    public static final int MAX_DOCUMENTS = 200;

    private final FindingStore store;

    SensitiveFindings(FindingStore store) {
        this.store = store;
    }

    /**
     * {@code category}: secret or pii; {@code severity}: high, medium or low; {@code count}: distinct
     * values found; {@code passages}: where (chunk ordinals, as in a document preview's passages).
     */
    public record SensitiveFinding(String type, String category, String severity, int count, List<Integer> passages,
            boolean inTitle) {
    }

    /** {@code severity}: the highest of its findings. */
    public record DocumentFindings(UUID documentId, String source, long scannedVersion, Instant scannedAt,
            String severity, List<SensitiveFinding> findings) {
    }

    public record Overview(long scannedDocuments, long documentsWithFindings, Instant lastScannedAt,
            List<DocumentFindings> documents) {
    }

    public Overview overview(UUID tenantId, int limit) {
        var totals = store.totals(tenantId);
        var documents = store.withFindings(tenantId, Math.min(Math.max(limit, 1), MAX_DOCUMENTS)).stream()
                .map(d -> {
                    var findings = d.findings().stream().map(f -> new SensitiveFinding(f.type(), f.category(),
                            f.severity(), f.count(), f.passages(), f.inTitle())).toList();
                    // the store orders findings by severity, highest first
                    return new DocumentFindings(d.documentId(), d.source(), d.scannedVersion(), d.scannedAt(),
                            findings.getFirst().severity(), findings);
                })
                .toList();
        return new Overview(totals.scannedDocuments(), totals.documentsWithFindings(), totals.lastScannedAt(), documents);
    }
}
