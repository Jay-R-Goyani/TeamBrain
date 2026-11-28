package com.teambrain.connectors.internal;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("teambrain.connectors")
public record ConnectorsProperties(Duration defaultSyncInterval, int pageRetries, Duration retryBackoff,
        Scheduler scheduler) {

    /** maxConcurrentSyncs: per instance; each running sync holds a database connection for its lock. */
    public record Scheduler(boolean enabled, Duration tick, int maxConcurrentSyncs) {
    }
}
