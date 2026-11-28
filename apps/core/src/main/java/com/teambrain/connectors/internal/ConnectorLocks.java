package com.teambrain.connectors.internal;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * One sync per connector at a time, across all app instances, using Postgres session-level
 * advisory locks. The lock lives on a dedicated pooled connection held for the whole sync;
 * if the process dies, Postgres drops the connection and the lock with it, so a crash can't
 * leave a connector stuck.
 */
@Component
public class ConnectorLocks {

    private static final Logger log = LoggerFactory.getLogger(ConnectorLocks.class);

    // first key of the two-int advisory lock form, so we don't clash with other lock users
    private static final int NAMESPACE = 0x54420001;

    private final DataSource dataSource;

    ConnectorLocks(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public Optional<Lock> tryAcquire(UUID connectorId) {
        Connection conn = null;
        try {
            conn = dataSource.getConnection();
            conn.setAutoCommit(true);
            if (call(conn, "SELECT pg_try_advisory_lock(?, ?)", connectorId)) {
                return Optional.of(new Lock(conn, connectorId));
            }
            conn.close();
            return Optional.empty();
        } catch (SQLException e) {
            closeQuietly(conn);
            throw new IllegalStateException("could not acquire connector lock", e);
        }
    }

    private static boolean call(Connection conn, String sql, UUID connectorId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, NAMESPACE);
            ps.setInt(2, connectorId.hashCode());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    private static void closeQuietly(Connection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException ignored) {
                // nothing useful to do
            }
        }
    }

    public static final class Lock implements AutoCloseable {

        private final Connection conn;
        private final UUID connectorId;
        private boolean released;

        private Lock(Connection conn, UUID connectorId) {
            this.conn = conn;
            this.connectorId = connectorId;
        }

        @Override
        public synchronized void close() {
            if (released) {
                return;
            }
            released = true;
            try {
                call(conn, "SELECT pg_advisory_unlock(?, ?)", connectorId);
                closeQuietly(conn);
            } catch (SQLException e) {
                // close() would only hand the connection back to the pool, still holding the lock;
                // abort() kills the physical connection so Postgres releases it
                log.warn("Unlock failed for connector {}; aborting the connection to release it", connectorId);
                try {
                    conn.abort(Runnable::run);
                } catch (SQLException ignored) {
                    closeQuietly(conn);
                }
            }
        }
    }
}
