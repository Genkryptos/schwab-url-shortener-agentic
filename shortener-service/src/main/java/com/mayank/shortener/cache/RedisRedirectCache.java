package com.mayank.shortener.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Redis-backed {@link RedirectCache}.
 *
 * <h2>Resilience: degrade, never fail</h2>
 * Every Redis call is wrapped so that an infrastructure failure (Redis down,
 * timeout, serialization error) can never propagate as a request failure — the
 * caller transparently falls back to the database. On the first failure we log
 * once at WARN and set a degraded flag; subsequent failures are suppressed until
 * a call succeeds again (which logs recovery once). This keeps a Redis outage
 * from flooding logs at request rate while still surfacing the condition.
 *
 * <p>Keys are namespaced {@code redirect:{code}} and values are the raw original
 * URL string.
 */
public class RedisRedirectCache implements RedirectCache {

    private static final Logger log = LoggerFactory.getLogger(RedisRedirectCache.class);
    private static final String KEY_PREFIX = "redirect:";

    private final StringRedisTemplate redis;
    private final AtomicBoolean degraded = new AtomicBoolean(false);

    public RedisRedirectCache(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public Optional<String> lookup(String shortCode) {
        try {
            Optional<String> value = Optional.ofNullable(redis.opsForValue().get(key(shortCode)));
            markHealthy();
            return value;
        } catch (RuntimeException e) {
            markDegraded("lookup", e);
            return Optional.empty(); // treat as a miss → caller hits the DB
        }
    }

    @Override
    public void store(String shortCode, String originalUrl, Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return; // nothing worth caching
        }
        try {
            redis.opsForValue().set(key(shortCode), originalUrl, ttl);
            markHealthy();
        } catch (RuntimeException e) {
            markDegraded("store", e);
        }
    }

    @Override
    public void evict(String shortCode) {
        try {
            redis.delete(key(shortCode));
            markHealthy();
        } catch (RuntimeException e) {
            markDegraded("evict", e);
        }
    }

    private static String key(String shortCode) {
        return KEY_PREFIX + shortCode;
    }

    private void markDegraded(String operation, RuntimeException e) {
        // Log WARN only on the transition into the degraded state, not per request.
        if (degraded.compareAndSet(false, true)) {
            log.warn("Redis redirect cache unavailable during {} — serving from DB; "
                    + "further cache failures suppressed until recovery", operation, e);
        }
    }

    private void markHealthy() {
        if (degraded.compareAndSet(true, false)) {
            log.info("Redis redirect cache recovered");
        }
    }
}
