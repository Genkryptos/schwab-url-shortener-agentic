package com.mayank.orchestrator.infrastructure.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.infrastructure.llm.LlmProperties.Provider;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Resolves {@code llm.provider} (default {@code anthropic}) to the single {@link LlmClient} bean the
 * engine and stages depend on. Adding or swapping a provider is a change here + in
 * {@link LlmProperties} + {@code application.yml} — nothing outside this package.
 *
 * <p><strong>Security:</strong> each provider's key comes from <em>its own</em> env var only; the key
 * value is read at call time via a supplier, never stored. Selecting a provider whose key env var is
 * unset <strong>fails fast at startup</strong>. One provider's adapter is wired with only its own
 * key, so a key can never be sent to another provider's endpoint.
 */
@Configuration
@EnableConfigurationProperties(LlmProperties.class)
public class LlmClientFactory {

    @Bean
    public LlmClient llmClient(LlmProperties properties, ObjectMapper objectMapper) {
        return create(properties, objectMapper, System::getenv);
    }

    /** Testable core: {@code env} resolves an env-var name to its value (real: {@code System::getenv}). */
    LlmClient create(LlmProperties properties, ObjectMapper objectMapper, UnaryOperator<String> env) {
        String provider = properties.provider() == null || properties.provider().isBlank()
                ? "anthropic"
                : properties.provider().toLowerCase(Locale.ROOT);

        return switch (provider) {
            case "anthropic" -> {
                Provider cfg = require(properties.anthropic(), provider);
                yield new AnthropicLlmClient(
                        objectMapper,
                        AnthropicLlmClient.defaultRestClient(),
                        cfg.baseUrl(),
                        cfg.model(),
                        keySupplier(cfg, env, provider),
                        Sleeper.real());
            }
            case "openai" -> openAiCompatible(properties.openai(), objectMapper, env, provider);
            case "openrouter" ->
                    openAiCompatible(properties.openrouter(), objectMapper, env, provider);
            default -> throw new IllegalStateException(
                    "Unknown llm.provider '" + provider
                            + "'. Supported: anthropic, openai, openrouter.");
        };
    }

    private LlmClient openAiCompatible(
            Provider cfg, ObjectMapper objectMapper, UnaryOperator<String> env, String provider) {
        Provider c = require(cfg, provider);
        return new OpenAiCompatibleLlmClient(
                objectMapper,
                OpenAiCompatibleLlmClient.defaultRestClient(),
                c.baseUrl(),
                c.model(),
                keySupplier(c, env, provider),
                c.httpReferer(),
                c.xTitle(),
                Sleeper.real());
    }

    private static Provider require(Provider cfg, String provider) {
        if (cfg == null || cfg.baseUrl() == null || cfg.baseUrl().isBlank()
                || cfg.keyEnv() == null || cfg.keyEnv().isBlank()) {
            throw new IllegalStateException(
                    "llm." + provider + " is selected but its config (base-url, key-env) is incomplete.");
        }
        return cfg;
    }

    /**
     * Validates the key env var is present <em>now</em> (fail fast at startup) and returns a supplier
     * that reads it at call time — so the key value is never held in a field.
     */
    private static Supplier<String> keySupplier(
            Provider cfg, UnaryOperator<String> env, String provider) {
        String envVar = cfg.keyEnv();
        String value = env.apply(envVar);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "LLM provider '" + provider + "' selected but env var " + envVar + " is not set.");
        }
        return () -> env.apply(envVar);
    }
}
