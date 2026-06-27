package com.mayank.orchestrator.engine.llm;

/**
 * Immutable request value object. {@link #systemPrompt} may be null (omitted from API call).
 * {@link #DEFAULT_MODEL} is the preferred model for SDLC orchestration tasks.
 */
public record LlmRequest(String model, String systemPrompt, String userPrompt) {

    public static final String DEFAULT_MODEL = "claude-opus-4-8";
}
