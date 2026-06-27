package com.mayank.shortener.cache;

import java.time.Duration;
import java.util.Optional;

/**
 * Cache for the redirect lookup only: short code → original URL.
 *
 * <p>This is a best-effort, side-cache. Implementations must be safe to ignore:
 * a {@link #lookup} miss or a failure simply means "go to the system of record".
 * Correctness never depends on cache state.
 *
 * <p>The interface exists because there are two real implementations —
 * {@link RedisRedirectCache} for normal operation and {@link NoOpRedirectCache}
 * when caching is disabled or Redis is absent — selected at wiring time.
 */
public interface RedirectCache {

    /** @return the cached original URL for {@code shortCode}, or empty on miss/failure. */
    Optional<String> lookup(String shortCode);

    /** Cache {@code originalUrl} for {@code shortCode} for at most {@code ttl}. Best-effort. */
    void store(String shortCode, String originalUrl, Duration ttl);

    /** Remove any cached mapping for {@code shortCode}. Best-effort. */
    void evict(String shortCode);
}
