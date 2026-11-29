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

    private final IndexingService indexing;

    IndexingWorkers(IndexingService indexing) {
        this.indexing = indexing;
    }

    // documents stored before indexing existed (or whose event was lost) are picked up at start
    @EventListener(ApplicationReadyEvent.class)
    void catchUp() {
        int n = indexing.enqueueMissing();
        if (n > 0) {
            log.info("Queued {} documents that had never been indexed", n);
        }
    }

    @Scheduled(fixedDelayString = "${teambrain.indexing.poll-interval}", initialDelayString = "PT10S")
    void index() {
        try {
            while (indexing.indexOnce() > 0) {
                // drain what's due, then wait for the next tick
            }
        } catch (RuntimeException e) {
            log.warn("Indexing round failed: {}", e.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelayString = "${teambrain.indexing.poll-interval}", initialDelayString = "PT15S")
    void embed() {
        try {
            while (indexing.embedOnce() > 0) {
                // keep up with new chunks
            }
        } catch (RuntimeException e) {
            log.warn("Embedding round failed: {}", e.getClass().getSimpleName());
        }
    }
}
