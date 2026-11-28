package com.teambrain.permissions.internal;

import com.teambrain.permissions.CacheState;
import com.teambrain.permissions.EffectivePrincipals;
import com.teambrain.permissions.PermissionsProperties;
import com.teambrain.permissions.UserRef;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/*
 * Principal sets in Redis, per tenant + user:
 *
 *   teambrain:permissions:principals:<tenant>:<user>   the set (JSON), expires after the TTL
 *   teambrain:permissions:gen:<tenant>:<user>          bumped when that user's access changes
 *   teambrain:permissions:tgen:<tenant>                bumped when the whole tenant's does
 *
 * An entry is used only if it names the same tenant and user, is younger than the TTL, and was
 * computed under the current generations. Generation keys never expire (a few bytes per user), so
 * an expired or evicted counter can't make an old entry match again. The generations are read *before* computing, so an
 * invalidation that lands while we compute makes the entry we then write unusable.
 *
 * Redis errors never grant anything: we skip the cache for a while and compute from the
 * database. Invalidations that fail are retried, and until they get through this instance
 * doesn't trust the cache for that tenant.
 */
@Component
public class PrincipalCache {

    private static final Logger log = LoggerFactory.getLogger(PrincipalCache.class);
    private static final String PREFIX = "teambrain:permissions:";

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final PermissionsProperties props;
    private final MeterRegistry meters;
    private final Clock clock;

    private volatile Instant skipUntil = Instant.MIN;
    // tenant -> until when this instance ignores cached entries (a failed invalidation is pending)
    private final ConcurrentHashMap<UUID, Instant> distrusted = new ConcurrentHashMap<>();
    private final ConcurrentHashMap.KeySetView<Pending, Boolean> pending = ConcurrentHashMap.newKeySet();

    public PrincipalCache(StringRedisTemplate redis, JsonMapper json, PermissionsProperties props, MeterRegistry meters,
            Clock clock) {
        this.redis = redis;
        this.json = json;
        this.props = props;
        this.meters = meters;
        this.clock = clock;
    }

    /** Generations at lookup time; needed to write the entry back. */
    public record Stamp(long user, long tenant) {
    }

    /** {@code hit} if a usable entry was found; {@code stamp} null if the cache can't be used now. */
    public record Lookup(EffectivePrincipals hit, Stamp stamp) {
    }

    record Entry(UUID tenantId, UUID userId, String tenantSlug, long userGen, long tenantGen, Instant computedAt,
            List<String> principals) {
    }

    private record Pending(UUID tenantId, UUID userId) {
    }

    public Lookup lookup(UserRef user) {
        if (!usable(user.tenantId())) {
            count("bypass");
            return new Lookup(null, null);
        }
        try {
            var values = redis.opsForValue().multiGet(List.of(key(user), genKey(user), tenantGenKey(user.tenantId())));
            var stamp = new Stamp(number(values.get(1)), number(values.get(2)));
            String raw = values.get(0);
            if (raw != null) {
                Entry e = json.readValue(raw, Entry.class);
                if (e.tenantId().equals(user.tenantId()) && e.userId().equals(user.userId())
                        && e.userGen() == stamp.user() && e.tenantGen() == stamp.tenant()
                        && e.computedAt().plus(props.cacheTtl()).isAfter(clock.instant())) {
                    count("hit");
                    return new Lookup(new EffectivePrincipals(e.tenantId(), e.tenantSlug(), e.userId(),
                            EffectivePrincipals.Status.ACTIVE, e.principals(), e.computedAt()), stamp);
                }
            }
            count("miss");
            return new Lookup(null, stamp);
        } catch (RuntimeException e) {
            unavailable("lookup", e);
            return new Lookup(null, null);
        }
    }

    public void put(UserRef user, EffectivePrincipals p, Stamp stamp) {
        try {
            var entry = new Entry(user.tenantId(), user.userId(), p.tenantSlug(), stamp.user(), stamp.tenant(),
                    p.computedAt(), p.principals());
            redis.opsForValue().set(key(user), json.writeValueAsString(entry), props.cacheTtl());
        } catch (RuntimeException e) {
            unavailable("write", e);
        }
    }

    public void invalidateUsers(UUID tenantId, Collection<UUID> userIds) {
        for (UUID userId : userIds) {
            invalidate(new Pending(tenantId, userId));
        }
    }

    public void invalidateTenant(UUID tenantId) {
        invalidate(new Pending(tenantId, null));
    }

    private boolean invalidate(Pending p) {
        String scope = p.userId() == null ? "tenant" : "user";
        try {
            if (p.userId() == null) {
                redis.opsForValue().increment(tenantGenKey(p.tenantId()));
            } else {
                var user = new UserRef(p.tenantId(), p.userId());
                redis.delete(key(user));
                redis.opsForValue().increment(genKey(user));
            }
            meters.counter("teambrain.permissions.cache.invalidations", "scope", scope, "result", "ok").increment();
            return true;
        } catch (RuntimeException e) {
            pending.add(p);
            // entries written before the change expire within the TTL at the latest
            distrusted.put(p.tenantId(), clock.instant().plus(props.cacheTtl()));
            meters.counter("teambrain.permissions.cache.invalidations", "scope", scope, "result", "failed").increment();
            unavailable("invalidate", e);
            return false;
        }
    }

    public CacheState state(UserRef user) {
        try {
            String raw = redis.opsForValue().get(key(user));
            if (raw == null) {
                return new CacheState(true, false, null, null);
            }
            Entry e = json.readValue(raw, Entry.class);
            return new CacheState(true, true, e.computedAt(), redis.getExpire(key(user)));
        } catch (RuntimeException e) {
            return new CacheState(false, false, null, null);
        }
    }

    /** Retries invalidations that failed while Redis was unreachable; stops at the first failure. */
    @Scheduled(fixedDelayString = "${teambrain.permissions.invalidation-retry:PT5S}")
    void retryPending() {
        for (Pending p : new ArrayList<>(pending)) {
            pending.remove(p);
            if (!invalidate(p)) {
                return;
            }
        }
    }

    private boolean usable(UUID tenantId) {
        if (!props.cacheEnabled() || clock.instant().isBefore(skipUntil)) {
            return false;
        }
        Instant until = distrusted.get(tenantId);
        if (until == null) {
            return true;
        }
        if (clock.instant().isAfter(until) && pending.stream().noneMatch(p -> p.tenantId().equals(tenantId))) {
            distrusted.remove(tenantId);
            return true;
        }
        return false;
    }

    private void unavailable(String operation, RuntimeException e) {
        count("error");
        if (clock.instant().isAfter(skipUntil)) {
            log.warn("Principal cache unavailable ({}), using the database for {}: {}", operation,
                    props.redisRetryAfter(), e.getClass().getSimpleName());
        }
        skipUntil = clock.instant().plus(props.redisRetryAfter());
    }

    private void count(String result) {
        meters.counter("teambrain.permissions.cache", "result", result).increment();
    }

    private static long number(String s) {
        return s == null ? 0 : Long.parseLong(s);
    }

    static String key(UserRef u) {
        return PREFIX + "principals:" + u.tenantId() + ":" + u.userId();
    }

    private static String genKey(UserRef u) {
        return PREFIX + "gen:" + u.tenantId() + ":" + u.userId();
    }

    private static String tenantGenKey(UUID tenantId) {
        return PREFIX + "tgen:" + tenantId;
    }
}
