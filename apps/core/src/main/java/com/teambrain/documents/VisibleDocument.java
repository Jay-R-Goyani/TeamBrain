package com.teambrain.documents;

import java.time.Instant;
import java.util.UUID;

/** A document a user may see in listings. Metadata only: content is read separately, after canRead. */
public record VisibleDocument(UUID id, String source, String externalId, String title, String url, String docType,
        Instant sourceUpdatedAt) {
}
