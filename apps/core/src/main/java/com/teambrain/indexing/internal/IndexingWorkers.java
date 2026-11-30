package com.teambrain.indexing.internal;

import com.teambrain.indexing.IndexingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

// Background loops; tests and one-off tasks turn them off and call IndexingService directly.
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "teambrain.indexing.worker-enabled", havingValue = "true")
class IndexingWorkers {

    private static final Logger log = LoggerFactory.getLogger(IndexingWorkers.class);

    // batches per tick: the scheduler's threads are shared with connector scheduling, purges and
    // cache retries, so a big backlog is worked off over several ticks instead of pinning a thread
    static final int MAX_BATCHES_PER_TICK = 10;

    private final IndexingService indexing;

    IndexingWorkers(IndexingService indexing) {
        this.indexing = indexing;
    }

    // documents stored before indexing existed (or whose event was lost) are picked up at start
    @EventListener(ApplicationReadyEvent.class)
    void catchUp() {
        int n = indexing.enqueueMissing();
        if (n > 0) {
            log.info("Queued {} documents that had never been indexed or whose index fell behind", n);
        }
    }

    // ... and every so often while running, in case a DocumentChanged listener failed or ran out of order
    @Scheduled(fixedDelayString = "${teambrain.indexing.catch-up-interval:PT10M}",
            initialDelayString = "${teambrain.indexing.catch-up-interval:PT10M}")
    void periodicCatchUp() {
        try {
            catchUp();
        } catch (RuntimeException e) {
            log.warn("Indexing catch-up failed: {}", e.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelayString = "${teambrain.indexing.poll-interval}", initialDelayString = "PT10S")
    void index() {
        try {
            for (int i = 0; i < MAX_BATCHES_PER_TICK && indexing.indexOnce() > 0; i++) {
                // work off what's due, then wait for the next tick
            }
        } catch (RuntimeException e) {
            log.warn("Indexing round failed: {}", e.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelayString = "${teambrain.indexing.poll-interval}", initialDelayString = "PT15S")
    void embed() {
        try {
            for (int i = 0; i < MAX_BATCHES_PER_TICK && indexing.embedOnce() > 0; i++) {
                // keep up with new chunks
            }
        } catch (RuntimeException e) {
            log.warn("Embedding round failed: {}", e.getClass().getSimpleName());
        }
    }
}
