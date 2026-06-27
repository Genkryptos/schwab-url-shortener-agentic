package com.mayank.shortener.ratelimit;

/**
 * Thrown when a client exceeds its request quota. Mapped to HTTP 429 with a
 * {@code Retry-After} header by the global exception handler.
 */
public class RateLimitExceededException extends RuntimeException {

    private final long retryAfterSeconds;

    public RateLimitExceededException(long retryAfterSeconds) {
        super("Rate limit exceeded");
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /** Seconds the client should wait before retrying. */
    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
