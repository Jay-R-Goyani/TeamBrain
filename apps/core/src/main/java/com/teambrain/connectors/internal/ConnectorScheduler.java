package com.teambrain.connectors.internal;

import com.teambrain.connectors.ConnectorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Every tick, starts the enabled connectors whose interval has passed. Several app instances
 * can run this at once; the advisory lock means only one of them syncs a given connector.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "teambrain.connectors.scheduler.enabled", havingValue = "true", matchIfMissing = true)
class ConnectorScheduler {

    private static final Logger log = LoggerFactory.getLogger(ConnectorScheduler.class);

    private final ConnectorService connectors;

    ConnectorScheduler(ConnectorService connectors) {
        this.connectors = connectors;
    }

    @Scheduled(fixedDelayString = "${teambrain.connectors.scheduler.tick}", initialDelayString = "PT30S")
    void tick() {
        try {
            int started = connectors.startDueSyncs();
            if (started > 0) {
                log.info("Scheduler started {} connector sync(s)", started);
            }
        } catch (RuntimeException e) {
            log.warn("Scheduler tick failed: {}", e.getMessage());
        }
    }
}
