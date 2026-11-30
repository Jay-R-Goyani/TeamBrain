package com.teambrain.connectors.internal;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Cleans up after syncs: runs left "running" by an instance that stopped (crash, kill, a shutdown
 * that didn't wait), and, daily, rows nobody needs any more.
 */
@Component
public class SyncHousekeeping {

    static final String INTERRUPTED = "interrupted (instance stopped)";

    private static final Logger log = LoggerFactory.getLogger(SyncHousekeeping.class);

    private final ConnectorRepository repository;
    private final ConnectorLocks locks;
    private final ConnectorsProperties props;

    SyncHousekeeping(ConnectorRepository repository, ConnectorLocks locks, ConnectorsProperties props) {
        this.repository = repository;
        this.locks = locks;
        this.props = props;
    }

    /**
     * Marks runs that nobody is running any more as failed. A live instance running a sync holds
     * the connector's advisory lock, so only connectors whose lock we can take are touched.
     */
    @EventListener(ApplicationReadyEvent.class)
    void onStart() {
        failInterruptedRuns();
    }

    public int failInterruptedRuns() {
        int failed = 0;
        try {
            for (UUID connectorId : repository.withRunningRuns()) {
                var lock = locks.tryAcquire(connectorId);
                if (lock.isEmpty()) {
                    continue;  // running somewhere right now
                }
                try {
                    failed += repository.failInterrupted(connectorId, INTERRUPTED);
                } finally {
                    lock.get().close();
                }
            }
        } catch (RuntimeException e) {
            log.warn("Couldn't clean up interrupted sync runs: {}", e.getClass().getSimpleName());
        }
        if (failed > 0) {
            log.info("Marked {} sync run(s) interrupted by an earlier stop as failed", failed);
        }
        return failed;
    }

    @Scheduled(cron = "${teambrain.connectors.purge.cron:0 15 4 * * *}")
    void scheduledPurge() {
        try {
            purge();
        } catch (RuntimeException e) {
            log.warn("Connector housekeeping failed: {}", e.getClass().getSimpleName());
        }
    }

    public ConnectorRepository.Purged purge() {
        var p = props.purge();
        var purged = repository.purge(p.webhookEventDays(), p.runDays(), p.keepRuns());
        log.info("Connector housekeeping: removed {} expired OAuth state(s), {} webhook event(s), {} old run(s)",
                purged.oauthStates(), purged.webhookEvents(), purged.runs());
        return purged;
    }
}
