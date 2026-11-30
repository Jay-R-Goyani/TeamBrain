package com.teambrain.graph.internal;

import com.teambrain.graph.GraphProcessing;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

// The background loop; tests and one-off tasks turn it off and call GraphProcessing directly.
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "teambrain.graph.worker-enabled", havingValue = "true")
class GraphWorkers {

    private static final Logger log = LoggerFactory.getLogger(GraphWorkers.class);
    // one instance extracts at a time: pending documents aren't claimed row by row, so two instances
    // would process (and garbage-collect) the same documents concurrently
    private static final long LOCK = 0x7465616d_67726170L;  // "teamgrap"
    // then the scheduler thread goes back to the pool; the rest waits for the next tick
    private static final int BATCHES_PER_TICK = 20;

    private final GraphProcessing processing;
    private final DataSource dataSource;

    GraphWorkers(GraphProcessing processing, DataSource dataSource) {
        this.processing = processing;
        this.dataSource = dataSource;
    }

    // after indexing: a document is only picked up once its current version is indexed
    @Scheduled(fixedDelayString = "${teambrain.graph.poll-interval}", initialDelayString = "PT20S")
    void process() {
        try (Connection lock = dataSource.getConnection()) {
            if (!advisory(lock, "SELECT pg_try_advisory_lock(?)")) {
                return;  // another instance is on it
            }
            try {
                for (int i = 0; i < BATCHES_PER_TICK && processing.processOnce() > 0; i++) {
                    // drain what's due, a bounded amount per tick
                }
            } finally {
                advisory(lock, "SELECT pg_advisory_unlock(?)");
            }
        } catch (SQLException | RuntimeException e) {
            log.warn("Graph round failed: {}", e.getClass().getSimpleName());
        }
    }

    private static boolean advisory(Connection c, String sql) throws SQLException {
        try (var st = c.prepareStatement(sql)) {
            st.setLong(1, LOCK);
            try (var rs = st.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }
}
