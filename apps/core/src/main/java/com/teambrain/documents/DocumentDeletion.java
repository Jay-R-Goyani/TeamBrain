package com.teambrain.documents;

import java.util.UUID;

/** The source says this document is gone as of {@code version}. */
public record DocumentDeletion(UUID tenantId, UUID connectorId, String source, String externalId, long version) {
}
