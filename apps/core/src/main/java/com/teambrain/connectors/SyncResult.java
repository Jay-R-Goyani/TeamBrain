package com.teambrain.connectors;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

public record SyncResult(UUID connectorId, UUID runId, String mode, Status status, SyncStats stats, String error) {

    public enum Status {
        SUCCEEDED, FAILED
    }

    public record SyncStats(int pages, int created, int updated, int permissionsUpdated, int deleted, int unchanged,
            int stale, int rejected, int quarantined, int identities, int retries, int rateLimited) {

        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("pages", pages);
            m.put("created", created);
            m.put("updated", updated);
            m.put("permissionsUpdated", permissionsUpdated);
            m.put("deleted", deleted);
            m.put("unchanged", unchanged);
            m.put("stale", stale);
            m.put("rejected", rejected);
            m.put("quarantined", quarantined);
            m.put("identities", identities);
            m.put("retries", retries);
            m.put("rateLimited", rateLimited);
            return m;
        }

        public int changed() {
            return created + updated + permissionsUpdated + deleted;
        }
    }
}
