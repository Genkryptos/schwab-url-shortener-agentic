package com.mayank.orchestrator.engine.governance;

import java.time.Duration;

/**
 * Configures how many times a stage may be retried and how long to wait between attempts.
 *
 * <p>Delay before attempt {@code n} (1-based) is {@code initialDelay * backoffMultiplier^(n-1)},
 * so attempt 1 starts immediately after the first failure, attempt 2 waits {@code initialDelay},
 * attempt 3 waits {@code initialDelay * multiplier}, etc.
 *
 * <p>Only {@link RetryableException} triggers a retry. Explicit {@code StageResult.Failure}
 * and non-retryable exceptions bypass the retry loop.
 */
public record RetryPolicy(int maxAttempts, Duration initialDelay, double backoffMultiplier) {

    public RetryPolicy {
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts must be >= 1");
        if (initialDelay.isNegative()) throw new IllegalArgumentException("initialDelay must be >= 0");
        if (backoffMultiplier < 1.0) throw new IllegalArgumentException("backoffMultiplier must be >= 1.0");
    }

    /** No retries — execute once and proceed directly to fallback on any exception. */
    public static RetryPolicy noRetry() {
        return new RetryPolicy(1, Duration.ZERO, 1.0);
    }

    public static RetryPolicy of(int maxAttempts, Duration initialDelay) {
        return new RetryPolicy(maxAttempts, initialDelay, 2.0);
    }

    /** Delay to wait before attempt {@code attempt} (1-based; attempt 1 = no delay). */
    public Duration delayBefore(int attempt) {
        if (attempt <= 1) return Duration.ZERO;
        long millis = (long) (initialDelay.toMillis() * Math.pow(backoffMultiplier, attempt - 2));
        return Duration.ofMillis(millis);
    }

    public boolean hasMoreAttempts(int currentAttempt) {
        return currentAttempt < maxAttempts;
    }
}
