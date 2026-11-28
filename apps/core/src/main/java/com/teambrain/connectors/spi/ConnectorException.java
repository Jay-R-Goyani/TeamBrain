package com.teambrain.connectors.spi;

/**
 * A fetch failed. Retryable failures (timeouts, rate limits, 5xx) are retried with backoff;
 * others (bad config, missing repository, 401/403) fail the run straight away. Messages end
 * up in sync_cursor.last_error, so never put credentials in them.
 */
public class ConnectorException extends Exception {

    private final boolean retryable;

    public ConnectorException(String message, boolean retryable) {
        this(message, retryable, null);
    }

    public ConnectorException(String message, boolean retryable, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }
}
