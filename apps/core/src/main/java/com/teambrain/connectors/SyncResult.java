package com.teambrain.connectors;

import java.util.Map;
import java.util.UUID;

public record SyncResult(UUID connectorId, Status status, SyncStats stats, String error) {

    public enum Status {
        SUCCEEDED, FAILED
    }

    /** Counters for one run. */
    public record SyncStats(int pages, int created, int updated, int deleted, int unchanged, int stale,
            int rejected) {

        public Map<String, Object> toMap() {
            return Map.of("pages", pages, "created", created, "updated", updated, "deleted", deleted,
                    "unchanged", unchanged, "stale", stale, "rejected", rejected);
        }

        public int changed() {
            return created + updated + deleted;
        }
    }
}
