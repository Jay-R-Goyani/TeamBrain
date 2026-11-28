package com.teambrain.connectors.spi;

import com.teambrain.permissions.Acl;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * A document as the source currently has it.
 *
 * @param externalId stable id within the source (never the title)
 * @param version    must increase whenever the document changes; older/equal versions are ignored
 * @param acl        who can read it at the source, translated to TeamBrain principals
 * @param content    raw content, stored in object storage as-is
 */
public record SourceDocument(String externalId, long version, String title, String url, String docType,
        Instant updatedAt, Map<String, Object> metadata, Acl acl, byte[] content, String contentType) {

    public SourceDocument {
        Objects.requireNonNull(externalId, "externalId");
        Objects.requireNonNull(acl, "acl");
        Objects.requireNonNull(content, "content");
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}
