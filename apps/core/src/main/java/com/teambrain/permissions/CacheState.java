package com.teambrain.permissions;

import java.time.Instant;

/** Admin view of one user's cache entry: is Redis reachable, is there an entry, how old, how long left. */
public record CacheState(boolean available, boolean cached, Instant computedAt, Long ttlSeconds) {
}
