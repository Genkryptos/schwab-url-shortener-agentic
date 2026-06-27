package com.mayank.shortener.ratelimit;

import com.mayank.shortener.config.ShortenerProperties;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Token-bucket rate limiter (Bucket4j), one bucket per client key.
 *
 * <h2>State scope</h2>
 * Buckets live in an in-memory map — <strong>per instance</strong>. That is
 * correct for a single node but does not coordinate across a horizontally scaled
 * fleet (each node would allow the full quota). For multi-instance enforcement,
 * back Bucket4j with a shared store (e.g. {@code bucket4j-redis}); the bucket
 * config and call sites stay the same, only the {@code Bucket} construction
 * changes. A shared store with key TTL would also bound memory, which this simple
 * map does not (it retains a bucket per distinct key).
 */
@Component
public class RateLimiter {

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final ShortenerProperties.RateLimit config;

    public RateLimiter(ShortenerProperties properties) {
        this.config = properties.rateLimit();
    }

    public boolean isEnabled() {
        return config.enabled();
    }

    /** Try to consume one token for {@code key}; the probe reports allow + wait time. */
    public ConsumptionProbe tryConsume(String key) {
        return buckets.computeIfAbsent(key, ignored -> newBucket()).tryConsumeAndReturnRemaining(1);
    }

    private Bucket newBucket() {
        Bandwidth limit = Bandwidth.builder()
                .capacity(config.capacity())
                .refillGreedy(config.capacity(), config.period())
                .build();
        return Bucket.builder().addLimit(limit).build();
    }
}
