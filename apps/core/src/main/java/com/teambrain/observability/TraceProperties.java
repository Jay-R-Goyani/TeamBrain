package com.teambrain.observability;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param store            keep request traces in the database for Admin → Requests
 * @param retention        how long they are kept
 * @param maxSpansPerTrace spans kept for one request; the rest are counted as dropped (a count over
 *                         hundreds of stale documents makes one permission-check span each)
 */
@ConfigurationProperties("teambrain.traces")
public record TraceProperties(boolean store, Duration retention, int maxSpansPerTrace) {
}
