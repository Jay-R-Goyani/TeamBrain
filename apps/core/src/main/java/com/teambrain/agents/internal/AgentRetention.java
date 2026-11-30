package com.teambrain.agents.internal;

import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Agent runs keep the user's request and step inputs: they go after the same time as conversations. */
@Component
class AgentRetention {

    private static final Logger log = LoggerFactory.getLogger(AgentRetention.class);

    private final AgentRepository tasks;
    private final Duration retention;
    private final Clock clock;

    AgentRetention(AgentRepository tasks, @Value("${teambrain.agents.retention:P90D}") Duration retention, Clock clock) {
        this.tasks = tasks;
        this.retention = retention;
        this.clock = clock;
    }

    @Scheduled(cron = "${teambrain.answers.retention-cron:0 30 3 * * *}")
    void purge() {
        int n = tasks.purgeOlderThan(clock.instant().minus(retention));
        if (n > 0) {
            log.info("Deleted {} agent runs older than {}", n, retention);
        }
    }
}
