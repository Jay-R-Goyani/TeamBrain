package com.teambrain.connectors;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.internal.ConnectorLocks;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class ConnectorLocksTests {

    @Autowired
    ConnectorLocks locks;

    @Autowired
    JdbcClient jdbc;

    @Test
    void secondHolderIsRefusedUntilTheFirstReleases() {
        UUID id = UUID.randomUUID();
        var first = locks.tryAcquire(id);
        assertThat(first).isPresent();
        assertThat(locks.tryAcquire(id)).isEmpty();
        // a different connector is unaffected
        locks.tryAcquire(UUID.randomUUID()).orElseThrow().close();

        first.get().close();
        var again = locks.tryAcquire(id);
        assertThat(again).isPresent();
        again.get().close();
    }

    @Test
    void lockIsVisibleToOtherSessionsLikeAnotherAppInstance() {
        UUID id = UUID.randomUUID();
        try (var lock = locks.tryAcquire(id).orElseThrow()) {
            // a plain SQL session (as another instance would use) can't take it either
            boolean got = jdbc.sql("SELECT pg_try_advisory_lock(?, ?)").params(0x54420001, id.hashCode())
                    .query(Boolean.class).single();
            assertThat(got).isFalse();
            assertThat(lock).isNotNull();
        }
    }
}
