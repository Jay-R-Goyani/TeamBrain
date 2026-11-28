package com.teambrain.documents;

import java.time.Instant;
import java.util.UUID;
import org.springframework.modulith.events.Externalized;

/**
 * Published when a document's stored state actually changes (created, content/metadata
 * updated, permissions changed, or deleted). Writes that change nothing don't publish it.
 *
 * <p>Sent to the Kafka topic {@value #TOPIC}, keyed by {@link #key()} so every change to one
 * document lands on the same partition, in order. The payload carries ids only; consumers
 * read the document itself (and must apply its ACL).
 */
@Externalized(DocumentChanged.TOPIC + "::#{key()}")
public record DocumentChanged(
        UUID tenantId,
        UUID documentId,
        UUID connectorId,
        String source,
        String externalId,
        long sourceVersion,
        ChangeType change,
        Instant occurredAt) {

    public static final String TOPIC = "connector.changes";

    /** PERMISSIONS: only the ACL (or permission state) changed. */
    public enum ChangeType {
        CREATED, UPDATED, PERMISSIONS, DELETED
    }

    public String key() {
        return tenantId + ":" + source + ":" + externalId;
    }
}
