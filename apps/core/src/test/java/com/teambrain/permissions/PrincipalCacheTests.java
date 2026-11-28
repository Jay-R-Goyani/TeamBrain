package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.identity.SourceIdentityBatch;
import com.teambrain.permissions.internal.PrincipalCache;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class PrincipalCacheTests extends PermissionTestSupport {

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    PrincipalCache cache;

    @Autowired
    PermissionsProperties props;

    @Autowired
    MeterRegistry meters;

    @Autowired
    JsonMapper json;

    static String key(UserRef u) {
        return "teambrain:permissions:principals:" + u.tenantId() + ":" + u.userId();
    }

    double count(String result) {
        var c = meters.find("teambrain.permissions.cache").tag("result", result).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void missComputesAndStoresThenHitReturnsTheSameSet() {
        var t = fixtures().tenant("pc");
        t.group("eng").member("eng", "ana").sync();
        double misses = count("miss");
        double hits = count("hit");
        var first = principals.principalsOf(t.ref("ana"));
        assertThat(count("miss")).isEqualTo(misses + 1);
        assertThat(redis.hasKey(key(t.ref("ana")))).isTrue();
        assertThat(redis.getExpire(key(t.ref("ana")))).isBetween(1L, props.cacheTtl().toSeconds());
        var second = principals.principalsOf(t.ref("ana"));
        assertThat(count("hit")).isEqualTo(hits + 1);
        assertThat(second).isEqualTo(first);
        assertThat(principals.cacheState(t.ref("ana")).cached()).isTrue();
    }

    @Test
    void anEntryOlderThanTheTtlIsNotUsed() {
        var t = fixtures().tenant("pc");
        t.group("eng").member("eng", "ana").sync();
        var user = t.ref("ana");
        principals.principalsOf(user);
        // rewrite the entry as if computed 6 minutes ago, with an extra group the user doesn't have
        var node = (ObjectNode) json.readTree(redis.opsForValue().get(key(user)));
        node.put("computedAt", Instant.now().minus(Duration.ofMinutes(6)).toString());
        node.putArray("principals").add(t.g("stale-group")).add(t.all());
        redis.opsForValue().set(key(user), json.writeValueAsString(node));
        assertThat(principals.principalsOf(user).principals()).doesNotContain(t.g("stale-group")).contains(t.g("eng"));
    }

    @Test
    void membershipChangeInvalidatesTheCachedSet() {
        var t = fixtures().tenant("pc");
        t.group("eng").group("hr").member("eng", "ana").sync();
        assertThat(principals.principalsOf(t.ref("ana")).principals()).contains(t.g("eng"));
        t.removeMember("eng", "ana").member("hr", "ana").sync();
        assertThat(principals.principalsOf(t.ref("ana")).principals()).contains(t.g("hr")).doesNotContain(t.g("eng"));
    }

    @Test
    void sourceMembershipChangeInvalidatesOnlyTheUsersItAffects() {
        var t = fixtures().tenant("pc");
        t.user("ana");
        t.user("bo");
        t.sync();
        t.source("slack", new SourceIdentityBatch(List.of(
                new SourceIdentityBatch.User("UA", "ana@x.test", true, "Ana", true, Map.of()),
                new SourceIdentityBatch.User("UB", "bo@x.test", true, "Bo", true, Map.of())),
                List.of(), List.of(new SourceIdentityBatch.GroupMembers("C1", List.of(
                        SourceIdentityBatch.Member.user("UA"),
                        SourceIdentityBatch.Member.user("UB"))))));
        principals.principalsOf(t.ref("ana"));
        principals.principalsOf(t.ref("bo"));
        // ana leaves the channel: her entry goes, bo's stays
        t.source("slack", new SourceIdentityBatch(List.of(), List.of(), List.of(
                new SourceIdentityBatch.GroupMembers("C1",
                        List.of(SourceIdentityBatch.Member.user("UB"))))));
        assertThat(redis.hasKey(key(t.ref("ana")))).isFalse();
        assertThat(redis.hasKey(key(t.ref("bo")))).isTrue();
        assertThat(principals.principalsOf(t.ref("ana")).principals()).doesNotContain(t.s("slack", "C1"));
        assertThat(principals.principalsOf(t.ref("bo")).principals()).contains(t.s("slack", "C1"));
    }

    @Test
    void entriesAreNeverReusedAcrossUsersOrTenants() {
        var a = fixtures().tenant("pc");
        a.group("eng").member("eng", "ana").sync();
        var b = fixtures().tenant("pd");
        b.user("ana");
        b.sync();
        var aUser = a.ref("ana");
        principals.principalsOf(aUser);
        String entry = redis.opsForValue().get(key(aUser));
        // plant a's entry under b's user, and under a's user id in b's tenant
        var bUser = b.ref("ana");
        redis.opsForValue().set(key(bUser), entry);
        redis.opsForValue().set(key(new UserRef(b.id, aUser.userId())), entry);
        assertThat(principals.principalsOf(bUser).principals()).containsExactly(b.all(), b.u("ana"));
        assertThat(principals.principalsOf(new UserRef(b.id, aUser.userId())).active()).isFalse();
        assertThat(key(aUser)).contains(a.id.toString()).isNotEqualTo(key(new UserRef(b.id, aUser.userId())));
    }

    @Test
    void anInvalidationDuringComputationMakesTheResultUnusable() {
        var t = fixtures().tenant("pc");
        t.group("eng").member("eng", "ana").sync();
        var user = t.ref("ana");
        var lookup = cache.lookup(user);              // reads the generations
        var computed = principals.compute(user);      // ...meanwhile access changes:
        cache.invalidateUsers(t.id, List.of(user.userId()));
        cache.put(user, computed, lookup.stamp());    // the late write carries the old generation
        assertThat(cache.lookup(user).hit()).isNull();
    }

    @Test
    void redisDownFallsBackToTheDatabaseAndNeverGrantsMore() {
        var t = fixtures().tenant("pc");
        t.group("eng").member("eng", "ana").sync();
        var factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 1),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(100)).build());
        factory.afterPropertiesSet();
        try {
            var broken = new StringRedisTemplate(factory);
            var registry = new SimpleMeterRegistry();
            var deadCache = new PrincipalCache(broken, json, props, registry, Clock.systemUTC());
            var service = new AccessPrincipals(users, deadCache, registry, Clock.systemUTC());

            var p = service.principalsOf(t.ref("ana"));
            assertThat(p.principals()).containsExactly(t.g("eng"), t.all(), t.u("ana"));
            assertThat(registry.find("teambrain.permissions.cache").tag("result", "error").counter().count()).isEqualTo(1);
            // further calls skip Redis for a while instead of waiting on it every time
            service.principalsOf(t.ref("ana"));
            assertThat(registry.find("teambrain.permissions.cache").tag("result", "bypass").counter().count()).isEqualTo(1);
            // a failed invalidation is kept for retry
            deadCache.invalidateUsers(t.id, List.of(UUID.randomUUID()));
            assertThat(registry.find("teambrain.permissions.cache.invalidations").tag("result", "failed").counter()
                    .count()).isEqualTo(1);
            // and a disabled user is still denied without the cache
            t.disable("ana");
            assertThat(service.principalsOf(t.ref("ana")).active()).isFalse();
        } finally {
            factory.destroy();
        }
    }
}
