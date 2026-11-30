package com.teambrain.audit.internal;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Audit events are kept for a fixed period (default 400 days), then deleted in a daily job. */
@Component
class AuditRetention {

    private static final Logger log = LoggerFactory.getLogger(AuditRetention.class);

    private final JdbcClient jdbc;
    private final Duration retention;
    private final Clock clock;

    AuditRetention(JdbcClient jdbc, @Value("${teambrain.audit.retention:P400D}") Duration retention, Clock clock) {
        this.jdbc = jdbc;
        this.retention = retention;
        this.clock = clock;
    }

    @Scheduled(cron = "${teambrain.audit.retention-cron:0 45 3 * * *}")
    void purge() {
        int n = jdbc.sql("DELETE FROM audit_event WHERE occurred_at < ?")
                .param(Timestamp.from(clock.instant().minus(retention))).update();
        if (n > 0) {
            log.info("Deleted {} audit events older than {}", n, retention);
        }
    }
}
