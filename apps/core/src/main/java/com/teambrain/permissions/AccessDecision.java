package com.teambrain.permissions;

/** Outcome of a permission check, with the reason (for logs, metrics and admin debugging). */
public record AccessDecision(boolean allowed, Reason reason) {

    public enum Reason {
        GRANTED,
        GRANTED_AFTER_SOURCE_CHECK,
        UNKNOWN_USER,
        USER_DISABLED,
        TENANT_SUSPENDED,
        TENANT_MISMATCH,
        NOT_FOUND,
        DELETED,
        PERMISSIONS_INCOMPLETE,
        INVALID_ACL,
        NOT_IN_ACL,
        STALE,
        STALE_UNVERIFIABLE,
        REVOKED_AT_SOURCE,
        DELETED_AT_SOURCE,
        SOURCE_TIMEOUT,
        SOURCE_UNAVAILABLE,
        ERROR
    }

    public static AccessDecision allow(Reason reason) {
        return new AccessDecision(true, reason);
    }

    public static AccessDecision deny(Reason reason) {
        return new AccessDecision(false, reason);
    }
}
