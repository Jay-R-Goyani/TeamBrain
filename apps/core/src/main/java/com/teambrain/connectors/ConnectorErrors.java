package com.teambrain.connectors;

import java.util.UUID;

/** Errors the connector API can raise; the admin API maps them to HTTP statuses. */
public final class ConnectorErrors {

    private ConnectorErrors() {
    }

    /** 404 */
    public static class NotFound extends RuntimeException {
        public NotFound(UUID id) {
            super("connector " + id + " not found");
        }
    }

    /** 400: the request itself is wrong (unknown type/tenant, bad config, credentials in config) */
    public static class Invalid extends RuntimeException {
        public Invalid(String message) {
            super(message);
        }
    }

    /** 409: conflicts with current state (duplicate, disabled, sync already running) */
    public static class Conflict extends RuntimeException {
        public Conflict(String message) {
            super(message);
        }
    }

    /** 409: this server already runs as many syncs as it may; try again shortly (the scheduler will). */
    public static class Busy extends Conflict {
        public Busy(int running) {
            super("this server is already running " + running + " syncs; try again in a minute");
        }
    }
}
