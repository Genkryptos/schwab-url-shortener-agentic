package com.mayank.orchestrator.engine.llm;

/** Immutable response value object carrying the first text block from the LLM reply. */
public record LlmResponse(String text) {}
