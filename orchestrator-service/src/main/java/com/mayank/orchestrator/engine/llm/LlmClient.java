package com.mayank.orchestrator.engine.llm;

/**
 * PORT — the engine's only dependency on language model capability.
 * Implementations live in {@code infrastructure}; stages depend only on this interface.
 * No Spring imports; the engine core stays framework-free.
 */
public interface LlmClient {
    LlmResponse complete(LlmRequest request);
}
