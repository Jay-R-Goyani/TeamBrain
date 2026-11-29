package com.teambrain.shared;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Fixed-window request limits per key (e.g. "search:<user>"), shared by all instances through
 * Redis. If Redis is unavailable the request is allowed: rate limiting protects capacity, it is
 * not an access control, and every request is still authenticated and permission-checked.
 */
@Component
public class RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

    private final StringRedisTemplate redis;

    RateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public boolean allow(String key, int perMinute) {
        if (perMinute <= 0) {
            return true;
        }
        String bucket = "teambrain:ratelimit:" + key + ":" + (System.currentTimeMillis() / 60_000);
        try {
            // the expiry is set when the key is created, so a key can never be left without one
            redis.opsForValue().setIfAbsent(bucket, "0", Duration.ofMinutes(2));
            Long n = redis.opsForValue().increment(bucket);
            return n == null || n <= perMinute;
        } catch (RuntimeException e) {
            log.debug("Rate limiter unavailable: {}", e.getClass().getSimpleName());
            return true;
        }
    }
}
