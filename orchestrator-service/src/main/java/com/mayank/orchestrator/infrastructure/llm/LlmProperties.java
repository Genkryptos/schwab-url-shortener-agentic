package com.mayank.orchestrator.infrastructure.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Provider selection + per-provider config, bound from {@code llm.*}. Each provider has its own
 * block (base URL, model, and the <em>name of</em> the env var holding its key — never the key
 * value). Adding a provider is a config + factory change inside this package only.
 */
@ConfigurationProperties(prefix = "llm")
public record LlmProperties(
        String provider, Provider anthropic, Provider openai, Provider openrouter) {

    /** {@code keyEnv} is the env var <em>name</em>; {@code httpReferer}/{@code xTitle} are OpenRouter-only. */
    public record Provider(
            String baseUrl, String model, String keyEnv, String httpReferer, String xTitle) {}
}
