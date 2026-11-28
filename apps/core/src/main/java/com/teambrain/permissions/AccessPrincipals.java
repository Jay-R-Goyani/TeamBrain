package com.teambrain.permissions;

import com.teambrain.identity.UserAccess;
import com.teambrain.identity.Users;
import com.teambrain.permissions.EffectivePrincipals.Status;
import com.teambrain.permissions.internal.PrincipalCache;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * {@code principalsOf(user)}: who a user is in ACL terms. Computed from PostgreSQL in one query
 * and cached in Redis for {@code teambrain.permissions.cache-ttl}. If Redis is down the set is
 * computed every time; if PostgreSQL is down this throws, and callers deny.
 */
@Service
public class AccessPrincipals {

    private static final Logger log = LoggerFactory.getLogger(AccessPrincipals.class);

    private final Users users;
    private final PrincipalCache cache;
    private final MeterRegistry meters;
    private final Clock clock;

    AccessPrincipals(Users users, PrincipalCache cache, MeterRegistry meters, Clock clock) {
        this.users = users;
        this.cache = cache;
        this.meters = meters;
        this.clock = clock;
    }

    public EffectivePrincipals principalsOf(UserRef user) {
        var sample = Timer.start(meters);
        var lookup = cache.lookup(user);
        if (lookup.hit() != null) {
            sample.stop(meters.timer("teambrain.permissions.principals", "cache", "hit"));
            return lookup.hit();
        }
        var computed = compute(user);
        if (computed.active() && lookup.stamp() != null) {
            cache.put(user, computed, lookup.stamp());
        }
        sample.stop(meters.timer("teambrain.permissions.principals", "cache", lookup.stamp() == null ? "bypass" : "miss"));
        return computed;
    }

    /** The user's effective groups: TeamBrain groups (with nesting) and source groups. */
    public List<String> groupsOf(UserRef user) {
        return principalsOf(user).groups();
    }

    /** Straight from the database, ignoring the cache. */
    public EffectivePrincipals compute(UserRef user) {
        Optional<UserAccess> found = users.access(user.tenantId(), user.userId());
        if (found.isEmpty()) {
            return EffectivePrincipals.none(user, null, Status.UNKNOWN_USER, clock.instant());
        }
        UserAccess a = found.get();
        if (!a.tenantActive()) {
            return EffectivePrincipals.none(user, a.tenantSlug(), Status.TENANT_SUSPENDED, clock.instant());
        }
        if (!a.userActive()) {
            return EffectivePrincipals.none(user, a.tenantSlug(), Status.USER_DISABLED, clock.instant());
        }
        String t = a.tenantSlug();
        var principals = new ArrayList<String>();
        principals.add(Principal.user(t, a.email()).toString());
        // every active user of the tenant is "everyone in the tenant"; connectors only write t:...:all
        // when the source really shared with everyone (see identity-and-permissions.md)
        principals.add(Principal.allOf(t).toString());
        for (String key : a.groupKeys()) {
            add(principals, () -> Principal.group(t, key));
        }
        for (var acc : a.sourceAccounts()) {
            add(principals, () -> Principal.sourceUser(t, acc.source(), acc.id()));
        }
        for (var g : a.sourceGroups()) {
            add(principals, () -> Principal.sourceGroup(t, g.source(), g.id()));
        }
        return new EffectivePrincipals(user.tenantId(), t, user.userId(), Status.ACTIVE, principals, clock.instant());
    }

    // an id the principal syntax can't represent grants nothing (it could never appear in an ACL)
    private static void add(List<String> out, Supplier<Principal> p) {
        try {
            out.add(p.get().toString());
        } catch (IllegalArgumentException e) {
            log.warn("Skipping a principal whose id can't be represented");
        }
    }

    public void invalidate(UUID tenantId, Collection<UUID> userIds) {
        cache.invalidateUsers(tenantId, userIds);
    }

    public void invalidateTenant(UUID tenantId) {
        cache.invalidateTenant(tenantId);
    }

    /** For admin debugging: whether a usable cached set exists and when it was computed. */
    public CacheState cacheState(UserRef user) {
        return cache.state(user);
    }
}
