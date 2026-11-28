package com.teambrain.documents;

import com.teambrain.permissions.Acl;
import java.util.UUID;

/**
 * Asks a document's source who may read it right now. Implemented by the connectors module;
 * used by the late permission check when stored permissions are too old to trust.
 * Implementations must be interruptible: the caller cancels after the timeout.
 */
public interface SourcePermissionCheck {

    enum Status {
        /** the source answered: {@code acl}/{@code complete} are current */
        CURRENT,
        /** the document no longer exists, or the connector can't see it any more */
        GONE,
        /** this connector type can't check a single document */
        UNSUPPORTED,
        /** couldn't ask (disabled, not authorized, error) */
        UNAVAILABLE
    }

    record Result(Status status, Acl acl, boolean complete, String detail) {

        public static Result current(Acl acl, boolean complete, String note) {
            return new Result(Status.CURRENT, acl, complete, note);
        }

        public static Result gone() {
            return new Result(Status.GONE, Acl.nobody(), true, null);
        }

        public static Result unsupported() {
            return new Result(Status.UNSUPPORTED, Acl.nobody(), false, null);
        }

        public static Result unavailable(String why) {
            return new Result(Status.UNAVAILABLE, Acl.nobody(), false, why);
        }
    }

    Result check(UUID tenantId, UUID connectorId, String externalId);
}
