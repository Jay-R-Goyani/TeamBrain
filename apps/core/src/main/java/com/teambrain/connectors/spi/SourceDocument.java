package com.teambrain.connectors.spi;

import com.teambrain.permissions.Acl;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * A document as the source currently has it. {@code externalId} must be stable (never the title)
 * and {@code version} must grow when the content changes. If the permissions couldn't be read,
 * use {@link #withIncompletePermissions}: nobody can read it until a later sync can.
 */
public record SourceDocument(String externalId, long version, String title, String url, String docType,
        Instant updatedAt, Map<String, Object> metadata, Acl acl, byte[] content, String contentType,
        boolean permissionsComplete, String permissionNote) {

    public SourceDocument {
        Objects.requireNonNull(externalId, "externalId");
        Objects.requireNonNull(acl, "acl");
        Objects.requireNonNull(content, "content");
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public SourceDocument(String externalId, long version, String title, String url, String docType,
            Instant updatedAt, Map<String, Object> metadata, Acl acl, byte[] content, String contentType) {
        this(externalId, version, title, url, docType, updatedAt, metadata, acl, content, contentType, true, null);
    }

    /** Same document, but quarantined: nobody may read it until permissions are known. */
    public SourceDocument withIncompletePermissions(String note) {
        return new SourceDocument(externalId, version, title, url, docType, updatedAt, metadata, Acl.nobody(),
                content, contentType, false, note);
    }
}
