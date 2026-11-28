package com.teambrain.connectors.spi;

import java.time.Instant;
import java.util.UUID;

public record SyncContext(UUID connectorId, String tenantSlug, Instant startedAt) {

    /** Long-running fetches should check this and stop early. */
    public boolean cancelled() {
        return Thread.currentThread().isInterrupted();
    }
}
