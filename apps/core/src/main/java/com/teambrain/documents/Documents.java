package com.teambrain.documents;

import com.teambrain.documents.internal.DocumentRepository;
import com.teambrain.documents.internal.DocumentRepository.StoredState;
import com.teambrain.documents.internal.ObjectStore;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Stores documents from connectors.
 *
 * <p>Every write is version-guarded: a version that isn't strictly newer than the stored one
 * is ignored, so replays and out-of-order pages can't roll a document back. Content goes to
 * object storage under a version-specific key before the row is updated, and
 * {@link DocumentChanged} is published in the same transaction as the row change (outbox).
 */
@Service
public class Documents {

    private final DocumentRepository repository;
    private final ObjectStore objects;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final Clock clock;

    Documents(DocumentRepository repository, ObjectStore objects, ApplicationEventPublisher events,
            TransactionTemplate tx, Clock clock) {
        this.repository = repository;
        this.objects = objects;
        this.events = events;
        this.tx = tx;
        this.clock = clock;
    }

    public WriteOutcome upsert(DocumentWrite doc) {
        doc.acl().requireTenant(doc.tenantSlug());
        String hash = sha256(doc.content());

        // cheap pre-check so unchanged documents don't get re-uploaded
        StoredState before = repository.find(doc.tenantId(), doc.source(), doc.externalId(), false);
        if (before != null && doc.version() <= before.version()) {
            return WriteOutcome.STALE;
        }
        if (before != null && before.sameAs(doc, hash)) {
            return tx.execute(s -> repository.bumpVersion(before.id(), doc.version(), doc.sourceUpdatedAt())
                    ? WriteOutcome.UNCHANGED : WriteOutcome.STALE);
        }

        String key = objectKey(doc.tenantId(), doc.source(), doc.externalId(), doc.version());
        objects.put(key, doc.content(), doc.contentType(), hash);

        WriteOutcome outcome = apply(doc, hash, key);
        // null: another writer inserted the row between our read and our insert. The row exists
        // now, so a second attempt takes the normal locked compare-and-update path.
        return outcome != null ? outcome : apply(doc, hash, key);
    }

    private WriteOutcome apply(DocumentWrite doc, String hash, String key) {
        return tx.execute(s -> {
            StoredState current = repository.find(doc.tenantId(), doc.source(), doc.externalId(), true);
            if (current == null) {
                UUID id = repository.insert(doc, hash, key);
                if (id == null) {
                    return null;
                }
                publish(doc.tenantId(), id, doc.connectorId(), doc.source(), doc.externalId(), doc.version(),
                        DocumentChanged.ChangeType.CREATED);
                return WriteOutcome.CREATED;
            }
            if (doc.version() <= current.version()) {
                return WriteOutcome.STALE;
            }
            if (current.sameAs(doc, hash)) {
                repository.bumpVersion(current.id(), doc.version(), doc.sourceUpdatedAt());
                return WriteOutcome.UNCHANGED;
            }
            repository.update(current.id(), doc, hash, key);
            publish(doc.tenantId(), current.id(), doc.connectorId(), doc.source(), doc.externalId(), doc.version(),
                    DocumentChanged.ChangeType.UPDATED);
            return WriteOutcome.UPDATED;
        });
    }

    public WriteOutcome delete(DocumentDeletion deletion) {
        return tx.execute(s -> {
            StoredState current = repository.find(deletion.tenantId(), deletion.source(), deletion.externalId(), true);
            if (current == null) {
                // remember the deletion so an older "create" arriving later can't resurrect it
                repository.insertTombstone(deletion);
                return WriteOutcome.UNCHANGED;
            }
            if (deletion.version() <= current.version()) {
                return WriteOutcome.STALE;
            }
            if (current.deleted()) {
                repository.bumpVersion(current.id(), deletion.version(), null);
                return WriteOutcome.UNCHANGED;
            }
            repository.markDeleted(current.id(), deletion.version(), deletion.connectorId());
            publish(deletion.tenantId(), current.id(), deletion.connectorId(), deletion.source(),
                    deletion.externalId(), deletion.version(), DocumentChanged.ChangeType.DELETED);
            return WriteOutcome.DELETED;
        });
    }

    /** {tenant}/{source}/{url-encoded external id}/{version} */
    public static String objectKey(UUID tenantId, String source, String externalId, long version) {
        return tenantId + "/" + source + "/" + URLEncoder.encode(externalId, StandardCharsets.UTF_8) + "/" + version;
    }

    private void publish(UUID tenantId, UUID documentId, UUID connectorId, String source, String externalId,
            long version, DocumentChanged.ChangeType change) {
        events.publishEvent(new DocumentChanged(tenantId, documentId, connectorId, source, externalId, version,
                change, clock.instant()));
    }

    static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
