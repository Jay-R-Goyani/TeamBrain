package com.teambrain.connectors.spi;

// Use UNKNOWN_VERSION when the source doesn't say (e.g. Drive "removed"); it then wins over what's stored,
// and the source listing the stored version again later brings the document back.
public record DeletedDocument(String externalId, long version) {

    public static final long UNKNOWN_VERSION = -1;

    public static DeletedDocument unknownVersion(String externalId) {
        return new DeletedDocument(externalId, UNKNOWN_VERSION);
    }
}
