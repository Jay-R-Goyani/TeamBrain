package com.teambrain.sensitive.internal;

import com.teambrain.documents.DocumentChanged;
import com.teambrain.documents.sensitive.FindingStore;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/*
 * A deleted document's findings go with it. Documents are soft-deleted (the row stays as a
 * tombstone), so the foreign-key cascade only covers rows that are really removed; this listener
 * covers the rest, after the deletion commits, through the event registry (a failed run is
 * republished on restart). Listings already hide deleted documents in the meantime, and a report
 * for a deleted document is refused. A revived document is scanned again (its UPDATED event).
 */
@Component
class DeletedDocuments {

    private final FindingStore store;

    DeletedDocuments(FindingStore store) {
        this.store = store;
    }

    @ApplicationModuleListener
    void on(DocumentChanged event) {
        if (event.change() == DocumentChanged.ChangeType.DELETED) {
            store.delete(event.tenantId(), event.documentId());
        }
    }
}
