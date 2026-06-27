package com.mayank.orchestrator.engine.governance;

/**
 * Marks a failure as potentially transient and eligible for retry by the engine.
 *
 * <p>Stages throw this when they know a retry might succeed (e.g. network timeout, rate-limit
 * backpressure). Any other exception is treated as non-retryable and bypasses the retry loop
 * directly to fallback. {@link com.mayank.orchestrator.engine.domain.StageResult.Failure} returned
 * explicitly is also non-retryable — it signals a deliberate, permanent decision.
 */
public final class RetryableException extends RuntimeException {

    public RetryableException(String message) {
        super(message);
    }

    public RetryableException(String message, Throwable cause) {
        super(message, cause);
    }
}
