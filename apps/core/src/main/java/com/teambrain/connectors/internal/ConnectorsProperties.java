package com.teambrain.connectors.internal;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param reconcileRestartAfterFailures a reconcile pass that failed this many times in a row is
 *        started over instead of resumed (failures also back the reconcile off, see ConnectorService)
 * @param allowedSiteSuffixes host suffixes an Atlassian siteUrl may have (https only); plain-http
 *        localhost sites are accepted only when the Atlassian endpoints themselves are local (fakes)
 * @param maxResponseBytes largest JSON response read from a source API
 */
@ConfigurationProperties("teambrain.connectors")
public record ConnectorsProperties(Duration defaultSyncInterval, int pageRetries, Duration retryBackoff,
        Scheduler scheduler,
        @DefaultValue("3") int reconcileRestartAfterFailures,
        @DefaultValue(".atlassian.net") List<String> allowedSiteSuffixes,
        @DefaultValue("33554432") long maxResponseBytes,
        @DefaultValue Purge purge) {

    /**
     * maxConcurrentSyncs: per instance, for every sync it starts (scheduled, manual, webhook); each
     * running sync holds a database connection for its lock.
     */
    public record Scheduler(boolean enabled, Duration tick, int maxConcurrentSyncs) {
    }

    /** Daily housekeeping: processed webhook events and old runs (keeping each connector's latest). */
    public record Purge(@DefaultValue("0 15 4 * * *") String cron, @DefaultValue("30") int webhookEventDays,
            @DefaultValue("90") int runDays, @DefaultValue("20") int keepRuns) {
    }
}
