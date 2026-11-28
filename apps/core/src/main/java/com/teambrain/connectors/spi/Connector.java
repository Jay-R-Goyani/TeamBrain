package com.teambrain.connectors.spi;

/**
 * Reads a source page by page; the framework does storage, cursors, retries, locking and events.
 * Must be resumable from any cursor it returned (a page may be fetched twice after a crash).
 */
public interface Connector {

    /** The page after {@code cursor} ({@link SyncCursor#START} on the first run). */
    SyncPage fetch(SyncCursor cursor, SyncContext context) throws ConnectorException;

    /** A quick, read-only call proving the credentials and config work. */
    default ConnectionTest testConnection() throws ConnectorException {
        return ConnectionTest.ok("no connection check for this connector type", null);
    }

    /** Whether {@link #currentPermissions} is implemented. */
    default boolean checksPermissions() {
        return false;
    }

    /**
     * Reads one document's current permissions from the source, for the late permission check.
     * Must be read-only and quick; the caller enforces a timeout and interrupts on expiry.
     */
    default SourcePermissions currentPermissions(String externalId, SyncContext context) throws ConnectorException {
        throw new UnsupportedOperationException("this connector can't check permissions of a single document");
    }
}
