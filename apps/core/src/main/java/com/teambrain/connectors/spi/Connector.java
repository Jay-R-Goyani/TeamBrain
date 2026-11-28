package com.teambrain.connectors.spi;

/**
 * Reads one source page by page. Implementations only fetch and translate; the framework
 * stores documents, saves the cursor after every page, retries, locks and publishes events.
 *
 * <p>A connector must be safe to resume from any cursor it has returned: the framework may
 * call {@link #fetch} again with the last saved cursor after a crash, so pages can be seen
 * twice. Document versions make that harmless.
 */
public interface Connector {

    /**
     * Returns the page that follows {@code cursor} ({@link SyncCursor#START} on the first run).
     * Throw {@link ConnectorException} with {@code retryable=true} for transient problems.
     */
    SyncPage fetch(SyncCursor cursor, SyncContext context) throws ConnectorException;
}
