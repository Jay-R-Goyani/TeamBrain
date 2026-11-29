package com.teambrain.graph.internal;

import com.teambrain.graph.GraphProcessing;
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

    private final GraphProcessing processing;

    GraphWorkers(GraphProcessing processing) {
        this.processing = processing;
    }

    // after indexing: a document is only picked up once its current version is indexed
    @Scheduled(fixedDelayString = "${teambrain.graph.poll-interval}", initialDelayString = "PT20S")
    void process() {
        try {
            while (processing.processOnce() > 0) {
                // drain what's due, then wait for the next tick
            }
        } catch (RuntimeException e) {
            log.warn("Graph round failed: {}", e.getClass().getSimpleName());
        }
    }
}
