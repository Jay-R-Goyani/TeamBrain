package com.teambrain.connectors.spi;

import com.teambrain.identity.SourceIdentityBatch;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * One batch from a source and the cursor to continue from ({@code hasMore=false} ends the run).
 *
 * <p>{@code seen}: ids that still exist but weren't returned (reconcile). {@code sweeps}: scopes
 * this pass covered completely; when the run succeeds, documents in them that weren't seen are
 * deleted. In an incremental run nothing is marked seen, so only declare a scope there when all
 * of it is gone (e.g. a Slack channel the bot lost). {@code skipped}: ids of items the connector
 * couldn't read (malformed data); the run counts them as rejected, and a reconcile treats them as
 * seen so their stored copy isn't swept (null or "" when the id itself was unreadable).
 */
public record SyncPage(List<SourceDocument> documents, List<DeletedDocument> deletions, SyncCursor next,
        boolean hasMore, SourceIdentityBatch identities, List<String> seen, List<SweepScope> sweeps,
        List<String> skipped) {

    /** External ids starting with the prefix ("" = all), optionally only those updated since notBefore. */
    public record SweepScope(String externalIdPrefix, Instant notBefore) {

        public static SweepScope everything() {
            return new SweepScope("", null);
        }
    }

    public SyncPage {
        documents = List.copyOf(documents);
        deletions = List.copyOf(deletions);
        seen = seen == null ? List.of() : List.copyOf(seen);
        sweeps = sweeps == null ? List.of() : List.copyOf(sweeps);
        skipped = skipped == null ? List.of() : skipped.stream().map(s -> s == null ? "" : s).toList();
        Objects.requireNonNull(next, "next cursor");
    }

    public SyncPage(List<SourceDocument> documents, List<DeletedDocument> deletions, SyncCursor next, boolean hasMore) {
        this(documents, deletions, next, hasMore, null, List.of(), List.of(), List.of());
    }

    public static SyncPage empty(SyncCursor next) {
        return new SyncPage(List.of(), List.of(), next, false);
    }

    public SyncPage withIdentities(SourceIdentityBatch batch) {
        return new SyncPage(documents, deletions, next, hasMore, batch, seen, sweeps, skipped);
    }

    public SyncPage withSeen(List<String> ids) {
        return new SyncPage(documents, deletions, next, hasMore, identities, ids, sweeps, skipped);
    }

    public SyncPage withSweeps(List<SweepScope> scopes) {
        return new SyncPage(documents, deletions, next, hasMore, identities, seen, scopes, skipped);
    }

    public SyncPage withSkipped(List<String> ids) {
        return new SyncPage(documents, deletions, next, hasMore, identities, seen, sweeps, ids);
    }
}
