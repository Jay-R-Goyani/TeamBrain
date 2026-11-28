package com.teambrain.documents;

import com.teambrain.permissions.Acl;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** A new or updated version of a document, as read from a source. */
public record DocumentWrite(
        UUID tenantId,
        String tenantSlug,
        UUID connectorId,
        String source,
        String externalId,
        long version,
        String title,
        String url,
        String docType,
        Instant sourceUpdatedAt,
        Map<String, Object> metadata,
        Acl acl,
        byte[] content,
        String contentType) {

    public DocumentWrite {
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(externalId, "externalId");
        Objects.requireNonNull(acl, "acl");
        Objects.requireNonNull(content, "content");
        if (version < 0) {
            throw new IllegalArgumentException("version must be >= 0");
        }
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        contentType = contentType == null ? "text/plain; charset=utf-8" : contentType;
    }
}
