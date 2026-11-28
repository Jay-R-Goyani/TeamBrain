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
}
