package com.mayank.orchestrator.infrastructure.llm;

/**
 * Typed failure for any LLM provider call: transport retries exhausted, a non-retryable HTTP error
 * (4xx), or a malformed response. A raw provider 5xx / {@code HttpServerErrorException} is never
 * allowed to escape an adapter — it is always wrapped here. Not a {@code RetryableException}, so the
 * engine routes it to the stage's fallback (the adapter has already done its bounded transport
 * retries). Messages carry status codes only — never the API key or the response body.
 */
public final class LlmException extends RuntimeException {

    public LlmException(String message) {
        super(message);
    }

    public LlmException(String message, Throwable cause) {
        super(message, cause);
    }
}
