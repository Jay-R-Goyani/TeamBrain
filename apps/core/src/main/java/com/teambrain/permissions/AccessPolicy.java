package com.teambrain.permissions;

import com.teambrain.permissions.AccessDecision.Reason;
import java.time.Duration;
import java.time.Instant;

/**
 * The rules, as plain functions. Every check that fails denies; there's no path that allows by
 * default. Order matters only for which reason gets reported.
 */
public final class AccessPolicy {

    private AccessPolicy() {
    }

    /**
     * Decision from what's stored. Returns {@link Reason#STALE} (denied) when everything else
     * allows but the permissions are too old to trust without asking the source.
     */
    public static AccessDecision decide(EffectivePrincipals who, DocumentFacts doc, Instant now, Duration maxStaleness) {
        switch (who.status()) {
            case UNKNOWN_USER -> {
                return AccessDecision.deny(Reason.UNKNOWN_USER);
            }
            case USER_DISABLED -> {
                return AccessDecision.deny(Reason.USER_DISABLED);
            }
            case TENANT_SUSPENDED -> {
                return AccessDecision.deny(Reason.TENANT_SUSPENDED);
            }
            case ACTIVE -> {
            }
        }
        if (doc == null) {
            return AccessDecision.deny(Reason.NOT_FOUND);
        }
        if (!doc.tenantId().equals(who.tenantId())) {
            return AccessDecision.deny(Reason.TENANT_MISMATCH);
        }
        if (doc.deleted()) {
            return AccessDecision.deny(Reason.DELETED);
        }
        if (!doc.permissionsComplete()) {
            return AccessDecision.deny(Reason.PERMISSIONS_INCOMPLETE);
        }
        if (!validFor(who.tenantSlug(), doc)) {
            return AccessDecision.deny(Reason.INVALID_ACL);
        }
        if (!who.matchesAny(doc.acl())) {
            return AccessDecision.deny(Reason.NOT_IN_ACL);
        }
        if (doc.permissionsAsOf() == null || doc.permissionsAsOf().plus(maxStaleness).isBefore(now)) {
            return AccessDecision.deny(Reason.STALE);
        }
        return AccessDecision.allow(Reason.GRANTED);
    }

    /**
     * After the source was asked: allowed only if the stored ACL allowed (checked by the caller
     * via {@link #decide}) <em>and</em> the source's current ACL allows too. A source answer can
     * therefore narrow access at check time, never widen it.
     */
    public static AccessDecision afterSourceCheck(EffectivePrincipals who, boolean exists, boolean complete, Acl current) {
        if (!exists) {
            return AccessDecision.deny(Reason.DELETED_AT_SOURCE);
        }
        if (!complete) {
            return AccessDecision.deny(Reason.PERMISSIONS_INCOMPLETE);
        }
        try {
            current.requireTenant(who.tenantSlug());
        } catch (IllegalArgumentException e) {
            return AccessDecision.deny(Reason.INVALID_ACL);
        }
        return who.matchesAny(current.principals())
                ? AccessDecision.allow(Reason.GRANTED_AFTER_SOURCE_CHECK)
                : AccessDecision.deny(Reason.REVOKED_AT_SOURCE);
    }

    // one malformed or foreign entry makes the whole ACL untrustworthy
    private static boolean validFor(String tenantSlug, DocumentFacts doc) {
        for (String p : doc.acl()) {
            try {
                if (!Principal.parse(p).belongsTo(tenantSlug)) {
                    return false;
                }
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
        return true;
    }
}
