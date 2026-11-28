package com.teambrain.permissions;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param cacheEnabled             cache principal sets in Redis
 * @param cacheTtl                 how long a cached principal set may be used (upper bound on staleness)
 * @param redisRetryAfter          after a Redis error, skip the cache this long
 * @param maxStaleness             permissions confirmed longer ago than this must be re-checked at the source
 * @param sourceCheckTimeout       how long a source check may take before access is denied
 * @param maxConcurrentSourceChecks more concurrent checks than this are denied rather than queued
 * @param maxVisibleResults        cap for the visibility API
 */
@ConfigurationProperties("teambrain.permissions")
public record PermissionsProperties(boolean cacheEnabled, Duration cacheTtl, Duration redisRetryAfter,
        Duration maxStaleness, Duration sourceCheckTimeout, int maxConcurrentSourceChecks, int maxVisibleResults) {
}
