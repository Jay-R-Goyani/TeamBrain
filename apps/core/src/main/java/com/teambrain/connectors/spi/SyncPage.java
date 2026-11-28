package com.teambrain.connectors.spi;

import java.util.List;
import java.util.Objects;

/**
 * One batch from a source: new/changed documents, deletions, and the cursor to continue from.
 * {@code hasMore=false} ends the run; the next run starts from {@code next}.
 */
public record SyncPage(List<SourceDocument> documents, List<DeletedDocument> deletions, SyncCursor next,
        boolean hasMore) {

    public SyncPage {
        documents = List.copyOf(documents);
        deletions = List.copyOf(deletions);
        Objects.requireNonNull(next, "next cursor");
    }

    public static SyncPage empty(SyncCursor next) {
        return new SyncPage(List.of(), List.of(), next, false);
    }
}
