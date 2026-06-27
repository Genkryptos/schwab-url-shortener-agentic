package com.mayank.orchestrator.infrastructure.llm;

/**
 * Signals that all transport-level retries inside {@link AnthropicLlmClient} were exhausted,
 * or that a non-retryable HTTP error (4xx) was received. Not a {@code RetryableException} —
 * the engine routes this directly to the stage's fallback path.
 */
public final class LlmTransportException extends RuntimeException {

    public LlmTransportException(String message) {
        super(message);
    }

    public LlmTransportException(String message, Throwable cause) {
        super(message, cause);
    }
}
