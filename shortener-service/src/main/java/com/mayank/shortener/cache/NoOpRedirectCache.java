package com.mayank.shortener.cache;

import java.time.Duration;
import java.util.Optional;

/**
 * No-op {@link RedirectCache}: every lookup misses and nothing is stored. Used
 * when caching is disabled ({@code shortener.cache.enabled=false}) or no Redis
 * is configured. With this in place every redirect resolves from the database.
 */
public class NoOpRedirectCache implements RedirectCache {

    @Override
    public Optional<String> lookup(String shortCode) {
        return Optional.empty();
    }

    @Override
    public void store(String shortCode, String originalUrl, Duration ttl) {
        // intentionally nothing
    }

    @Override
    public void evict(String shortCode) {
        // intentionally nothing
    }
}
