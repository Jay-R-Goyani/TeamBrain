package com.teambrain.permissions;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param cacheEnabled             cache principal sets in Redis
 * @param cacheTtl                 how long a cached principal set may be used (upper bound on staleness)
 * @param redisRetryAfter          after a Redis error, skip the cache this long
 * @param maxStaleness             permissions confirmed longer ago than this must be re-checked at the source
 * @param sourceCheckTimeout       how long a source check may take before access is denied
 * @param sourceCheckTimeouts      the same per source type (e.g. confluence), where it differs
 * @param sourceCheckBackgroundLimit how long a timed-out check may go on in the background to store its answer
 * @param maxConcurrentSourceChecks more concurrent checks than this are denied rather than queued
 * @param maxVisibleResults        cap for the visibility API
 */
@ConfigurationProperties("teambrain.permissions")
public record PermissionsProperties(boolean cacheEnabled, Duration cacheTtl, Duration redisRetryAfter,
        Duration maxStaleness, Duration sourceCheckTimeout, Map<String, Duration> sourceCheckTimeouts,
        Duration sourceCheckBackgroundLimit, int maxConcurrentSourceChecks, int maxVisibleResults) {

    public PermissionsProperties {
        sourceCheckTimeouts = sourceCheckTimeouts == null ? Map.of() : Map.copyOf(sourceCheckTimeouts);
        if (sourceCheckBackgroundLimit == null || sourceCheckBackgroundLimit.compareTo(sourceCheckTimeout) < 0) {
            sourceCheckBackgroundLimit = sourceCheckTimeout;
        }
    }

    /** How long the late check waits for this source type. */
    public Duration sourceCheckTimeout(String source) {
        return source == null ? sourceCheckTimeout : sourceCheckTimeouts.getOrDefault(source, sourceCheckTimeout);
    }
}
