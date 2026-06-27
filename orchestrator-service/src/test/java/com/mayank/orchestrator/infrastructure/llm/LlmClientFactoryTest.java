package com.mayank.orchestrator.infrastructure.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.llm.LlmRequest;
import com.mayank.orchestrator.infrastructure.llm.LlmProperties.Provider;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Provider resolution, fail-fast, and cross-provider key isolation — no real network/keys. */
class LlmClientFactoryTest {

    private final LlmClientFactory factory = new LlmClientFactory();
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static LlmProperties props(String provider, String openAiBaseUrl) {
        return new LlmProperties(
                provider,
                new Provider("https://api.anthropic.com/v1/messages", "claude-opus-4-8",
                        "ANTHROPIC_API_KEY", null, null),
                new Provider(openAiBaseUrl, "gpt-4o-mini", "OPENAI_API_KEY", null, null),
                new Provider("https://openrouter.ai/api/v1", "openai/gpt-4o-mini",
                        "OPENROUTER_API_KEY", "https://app", "Title"));
    }

    private static UnaryOperator<String> env(Map<String, String> m) {
        return m::get;
    }

    // ── resolution ──────────────────────────────────────────────────────────────

    @Test
    void resolvesAllThreeProvidersToTheCorrectAdapter() {
        LlmClient anthropic = factory.create(props("anthropic", "x"), mapper,
                env(Map.of("ANTHROPIC_API_KEY", "ak")));
        LlmClient openai = factory.create(props("openai", "https://api.openai.com/v1"), mapper,
                env(Map.of("OPENAI_API_KEY", "ok")));
        LlmClient openrouter = factory.create(props("openrouter", "x"), mapper,
                env(Map.of("OPENROUTER_API_KEY", "rk")));

        assertThat(anthropic).isInstanceOf(AnthropicLlmClient.class);
        assertThat(openai).isInstanceOf(OpenAiCompatibleLlmClient.class);
        // OpenRouter reuses the SAME adapter as openai — only config differs.
        assertThat(openrouter).isInstanceOf(OpenAiCompatibleLlmClient.class);
    }

    @Test
    void defaultsToAnthropic_whenProviderBlank() {
        LlmClient client = factory.create(props(null, "x"), mapper,
                env(Map.of("ANTHROPIC_API_KEY", "ak")));
        assertThat(client).isInstanceOf(AnthropicLlmClient.class);
    }

    @Test
    void unknownProvider_throws() {
        assertThatThrownBy(() -> factory.create(props("gemini", "x"), mapper, env(Map.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unknown llm.provider 'gemini'");
    }

    // ── fail-fast on missing key ────────────────────────────────────────────────

    @Test
    void missingKeyEnvVar_failsFast_namingTheVar() {
        // openai selected but OPENAI_API_KEY absent from the environment.
        assertThatThrownBy(() ->
                factory.create(props("openai", "https://api.openai.com/v1"), mapper, env(Map.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OPENAI_API_KEY")
                .hasMessageContaining("openai");
    }

    // ── security: each provider's key is read from its own var, sent to its own URL ──

    @Test
    void selectedProvider_usesItsOwnKey_neverAnotherProviders() throws IOException {
        AtomicReference<String> auth = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", (HttpExchange ex) -> {
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            ex.getRequestBody().readAllBytes();
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        String base = "http://localhost:" + server.getAddress().getPort() + "/v1";

        // Both keys present; openai is selected — only OPENAI_API_KEY must be used.
        LlmClient client = factory.create(props("openai", base), mapper,
                env(Map.of("OPENAI_API_KEY", "openai-secret", "ANTHROPIC_API_KEY", "anthropic-secret")));
        client.complete(new LlmRequest("m", "sys", "usr"));

        assertThat(auth.get()).isEqualTo("Bearer openai-secret");
        assertThat(auth.get()).doesNotContain("anthropic-secret");
    }
}
