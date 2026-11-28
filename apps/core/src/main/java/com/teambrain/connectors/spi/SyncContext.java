package com.teambrain.connectors.spi;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * @param mode  RECONCILE walks the whole source so deletions and permission drift can be swept
 * @param hints ids webhooks reported as changed since the last run; re-check these first
 */
public record SyncContext(UUID connectorId, String tenantSlug, Instant startedAt, Mode mode, UUID runId,
        List<String> hints) {

    public enum Mode {
        INCREMENTAL, RECONCILE
    }

    public SyncContext {
        hints = hints == null ? List.of() : List.copyOf(hints);
    }

    public SyncContext(UUID connectorId, String tenantSlug, Instant startedAt) {
        this(connectorId, tenantSlug, startedAt, Mode.INCREMENTAL, null, List.of());
    }

    public boolean reconcile() {
        return mode == Mode.RECONCILE;
    }

    /** Long-running fetches should check this and stop early. */
    public boolean cancelled() {
        return Thread.currentThread().isInterrupted();
    }
}
