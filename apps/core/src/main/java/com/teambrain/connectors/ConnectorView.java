package com.teambrain.connectors;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A connector as shown to admins. Secret values never appear here, only their names. */
public record ConnectorView(UUID id, String tenant, String type, String name, Map<String, Object> config,
        boolean enabled, Integer syncIntervalSeconds, List<String> secretNames, SyncStatus sync, Instant createdAt) {

    public record SyncStatus(String status, Instant lastAttemptAt, Instant lastSuccessAt, String lastError,
            int consecutiveFailures, Map<String, Object> lastRun) {
    }
}
