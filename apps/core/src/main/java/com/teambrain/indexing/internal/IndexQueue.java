package com.teambrain.indexing.internal;

import com.teambrain.documents.DocumentChanged;
import com.teambrain.documents.indexing.ChunkStore;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/*
 * Turns document changes into queue entries. Runs after the document's transaction commits, through
 * Spring Modulith's event registry: an event whose listener failed (or never ran because the app
 * stopped) is republished on restart, so no change is lost. Deletions take effect here and now;
 * search also hides deleted documents by itself (it joins the document row).
 */
@Component
class IndexQueue {

    private final IndexStateRepository state;
    private final ChunkStore chunks;

    IndexQueue(IndexStateRepository state, ChunkStore chunks) {
        this.state = state;
        this.chunks = chunks;
    }

    @ApplicationModuleListener
    void on(DocumentChanged event) {
        switch (event.change()) {
            case CREATED, UPDATED -> state.enqueue(event.tenantId(), event.documentId(), event.sourceVersion());
            case DELETED -> {
                chunks.delete(event.tenantId(), event.documentId());
                state.markDeleted(event.tenantId(), event.documentId());
            }
            // the ACL lives on the document row, which search joins: nothing to re-index
            case PERMISSIONS -> {
            }
        }
    }
}
