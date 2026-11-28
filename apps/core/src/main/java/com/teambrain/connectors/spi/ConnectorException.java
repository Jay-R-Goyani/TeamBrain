package com.teambrain.connectors.spi;

import java.time.Duration;

/**
 * A fetch failed. TRANSIENT and RATE_LIMITED are retried (honouring Retry-After); AUTH marks the
 * connector for reauthorization; PERMANENT fails the run. The message ends up in sync status, so
 * keep credentials and content out of it.
 */
public class ConnectorException extends Exception {

    public enum Kind {
        TRANSIENT, RATE_LIMITED, AUTH, PERMANENT
    }

    private final Kind kind;
    private final Duration retryAfter;

    public ConnectorException(String message, boolean retryable) {
        this(message, retryable, null);
    }

    public ConnectorException(String message, boolean retryable, Throwable cause) {
        this(retryable ? Kind.TRANSIENT : Kind.PERMANENT, message, null, cause);
    }

    public ConnectorException(Kind kind, String message, Duration retryAfter, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.retryAfter = retryAfter;
    }

    public static ConnectorException rateLimited(String message, Duration retryAfter) {
        return new ConnectorException(Kind.RATE_LIMITED, message, retryAfter, null);
    }

    public static ConnectorException auth(String message) {
        return new ConnectorException(Kind.AUTH, message, null, null);
    }

    public static ConnectorException permanent(String message) {
        return new ConnectorException(Kind.PERMANENT, message, null, null);
    }

    public static ConnectorException transientFailure(String message, Throwable cause) {
        return new ConnectorException(Kind.TRANSIENT, message, null, cause);
    }

    public Kind kind() {
        return kind;
    }

    /** Server-suggested wait before retrying, if it gave one. */
    public Duration retryAfter() {
        return retryAfter;
    }

    public boolean retryable() {
        return kind == Kind.TRANSIENT || kind == Kind.RATE_LIMITED;
    }
}
