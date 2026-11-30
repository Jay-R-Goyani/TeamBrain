package com.teambrain.documents;

import com.teambrain.documents.internal.DocumentRepository;
import com.teambrain.documents.internal.DocumentRepository.StoredState;
import com.teambrain.documents.internal.ObjectStore;
import com.teambrain.permissions.Acl;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Stores documents from connectors. Content only moves forward (strictly newer version); the ACL
 * moves forward by observation time, since some sources change access without a new version.
 * A deletion without a version (sweeps, connector removal, the late check) keeps the stored
 * version, and the same version written again revives the document (as UPDATED); a versioned
 * deletion rejects everything up to its version. DocumentChanged is published in the row's transaction (outbox).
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
        Instant observed = doc.aclObservedAt() != null ? doc.aclObservedAt() : clock.instant();

        // cheap pre-check so unchanged documents don't get re-uploaded
        StoredState before = repository.find(doc.tenantId(), doc.source(), doc.externalId(), false);
        if (before != null && !before.acceptsContent(doc)) {
            return before.permissionsDifferFrom(doc) && (before.observedBefore(observed) || before.narrowedBy(doc))
                    ? updatePermissions(doc, observed) : WriteOutcome.STALE;
        }
        if (before != null && before.sameAs(doc, hash)) {
            return tx.execute(s -> repository.bumpVersion(before.id(), doc.version(), doc.sourceUpdatedAt())
                    ? WriteOutcome.UNCHANGED : WriteOutcome.STALE);
        }

        String key = objectKey(doc.tenantId(), doc.source(), doc.externalId(), doc.version());
        objects.put(key, doc.content(), doc.contentType(), hash);

        WriteOutcome outcome = apply(doc, hash, key, observed);
        // null: another writer inserted the row between our read and our insert. The row exists
        // now, so a second attempt takes the normal locked compare-and-update path.
        return outcome != null ? outcome : apply(doc, hash, key, observed);
    }

    private WriteOutcome apply(DocumentWrite doc, String hash, String key, Instant observed) {
        return tx.execute(s -> {
            StoredState current = repository.find(doc.tenantId(), doc.source(), doc.externalId(), true);
            if (current == null) {
                UUID id = repository.insert(doc, hash, key, observed);
                if (id == null) {
                    return null;
                }
                publish(doc.tenantId(), id, doc.connectorId(), doc.source(), doc.externalId(), doc.version(),
                        DocumentChanged.ChangeType.CREATED);
                return WriteOutcome.CREATED;
            }
            if (!current.acceptsContent(doc)) {
                return WriteOutcome.STALE;
            }
            // (sameAs is false for a deleted row, so a revived document always goes through update)
            if (current.sameAs(doc, hash)) {
                repository.bumpVersion(current.id(), doc.version(), doc.sourceUpdatedAt());
                return WriteOutcome.UNCHANGED;
            }
            repository.update(current.id(), doc, hash, key, observed);
            publish(doc.tenantId(), current.id(), doc.connectorId(), doc.source(), doc.externalId(), doc.version(),
                    DocumentChanged.ChangeType.UPDATED);
            return WriteOutcome.UPDATED;
        });
    }

    private WriteOutcome updatePermissions(DocumentWrite doc, Instant observed) {
        return tx.execute(s -> {
            StoredState current = repository.find(doc.tenantId(), doc.source(), doc.externalId(), true);
            // newer observations win; a narrower ACL wins even if read earlier (an older narrowing can
            // only deny too much until the next read, never let anyone in)
            if (current == null || current.deleted() || !current.permissionsDifferFrom(doc)
                    || !(current.observedBefore(observed) || current.narrowedBy(doc))) {
                return WriteOutcome.STALE;
            }
            repository.updatePermissions(current.id(), doc, observed);
            publish(doc.tenantId(), current.id(), doc.connectorId(), doc.source(), doc.externalId(), current.version(),
                    DocumentChanged.ChangeType.PERMISSIONS);
            return WriteOutcome.PERMISSIONS_UPDATED;
        });
    }

    public WriteOutcome delete(DocumentDeletion deletion) {
        return tx.execute(s -> {
            StoredState current = repository.find(deletion.tenantId(), deletion.source(), deletion.externalId(), true);
            boolean unversioned = deletion.version() < 0;
            if (current == null) {
                // remember the deletion so an older "create" arriving later can't resurrect it
                // (without a version, any version of it can: we don't know which one was deleted)
                repository.insertTombstone(deletion, Math.max(deletion.version(), 0), unversioned);
                return WriteOutcome.UNCHANGED;
            }
            long version;
            if (unversioned) {
                // unknown version (sweep, connector removal, late check): the deletion wins over what
                // we have, but keeps its version, so the source listing that version again revives it
                if (current.deleted()) {
                    return WriteOutcome.UNCHANGED;
                }
                version = current.version();
            } else {
                version = deletion.version();
                boolean pinsUnversioned = current.deleted() && current.deletedUnversioned()
                        && version == current.version();
                if (version < current.version() || (version == current.version() && !pinsUnversioned)) {
                    return WriteOutcome.STALE;
                }
                if (current.deleted()) {
                    repository.confirmTombstone(current.id(), version);
                    return WriteOutcome.UNCHANGED;
                }
            }
            repository.markDeleted(current.id(), version, deletion.connectorId(), unversioned);
            publish(deletion.tenantId(), current.id(), deletion.connectorId(), deletion.source(),
                    deletion.externalId(), version, DocumentChanged.ChangeType.DELETED);
            return WriteOutcome.DELETED;
        });
    }


    /**
     * Stores permissions just read from the source by the late check. Applied only if newer than
     * what's stored; incomplete means nobody. Publishes a PERMISSIONS change if anything changed.
     * Returns whether the stored ACL changed.
     */
    public boolean applyCheckedPermissions(UUID tenantId, String tenantSlug, UUID documentId, Acl acl,
            boolean complete, String note, Instant observedAt) {
        acl.requireTenant(tenantSlug);
        return Boolean.TRUE.equals(tx.execute(s -> {
            var row = repository.lockPermissions(tenantId, documentId);
            if (row == null || row.deleted()
                    || (row.aclObservedAt() != null && !row.aclObservedAt().isBefore(observedAt))) {
                return false;
            }
            List<String> principals = complete ? acl.principals() : List.of();
            String state = complete ? "complete" : "incomplete";
            repository.setPermissions(row.id(), principals, state, complete ? null : note, observedAt);
            boolean changed = !row.acl().equals(principals) || !row.permissionState().equals(state);
            if (changed) {
                publish(tenantId, row.id(), row.connectorId(), row.source(), row.externalId(), row.version(),
                        DocumentChanged.ChangeType.PERMISSIONS);
            }
            return changed;
        }));
    }

    /** Tombstones a document its source says is gone (found by the late check). */
    public WriteOutcome deleteChecked(UUID tenantId, UUID documentId) {
        var row = tx.execute(s -> repository.lockPermissions(tenantId, documentId));
        if (row == null || row.deleted()) {
            return WriteOutcome.UNCHANGED;
        }
        return delete(new DocumentDeletion(tenantId, row.connectorId(), row.source(), row.externalId(),
                DocumentDeletion.UNKNOWN_VERSION));
    }

    public void markSeen(UUID tenantId, String source, List<String> externalIds, UUID runId) {
        if (!externalIds.isEmpty()) {
            repository.markSeen(tenantId, source, externalIds, runId);
        }
    }

    /** Deletes live documents in the scope that run {@code runId} didn't see; returns the count. */
    public int sweep(UUID tenantId, String source, UUID connectorId, UUID runId, String externalIdPrefix,
            Instant notBefore) {
        int deleted = 0;
        for (String externalId : repository.unseen(tenantId, source, runId, externalIdPrefix, notBefore)) {
            var deletion = new DocumentDeletion(tenantId, connectorId, source, externalId,
                    DocumentDeletion.UNKNOWN_VERSION);
            if (delete(deletion) == WriteOutcome.DELETED) {
                deleted++;
            }
        }
        return deleted;
    }

    /** Deletes every live document of a source (used when a connector is removed). */
    public int deleteAll(UUID tenantId, String source, UUID connectorId) {
        return sweep(tenantId, source, connectorId, new UUID(0, 0), "", null);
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
