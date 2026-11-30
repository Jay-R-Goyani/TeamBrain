package com.teambrain.documents;

import java.util.UUID;

/**
 * The source says this document is gone as of {@code version}; {@link #UNKNOWN_VERSION} when
 * it didn't say (the stored version is kept, and writing it again brings the document back).
 */
public record DocumentDeletion(UUID tenantId, UUID connectorId, String source, String externalId, long version) {

    public static final long UNKNOWN_VERSION = -1;
}
