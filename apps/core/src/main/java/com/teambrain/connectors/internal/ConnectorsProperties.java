package com.teambrain.connectors.internal;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("teambrain.connectors")
public record ConnectorsProperties(Duration defaultSyncInterval, int pageRetries, Duration retryBackoff,
        Scheduler scheduler) {

    public record Scheduler(boolean enabled, Duration tick) {
    }
}
