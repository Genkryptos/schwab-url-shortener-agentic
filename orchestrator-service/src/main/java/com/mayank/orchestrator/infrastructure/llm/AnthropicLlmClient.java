package com.mayank.orchestrator.infrastructure.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.llm.LlmRequest;
import com.mayank.orchestrator.engine.llm.LlmResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;

/**
 * Adapter for the Anthropic Messages API: {@code POST {baseUrl}} (the full
 * {@code /v1/messages} endpoint) in the Anthropic schema.
 *
 * <p><strong>Schema mapping (internal → Anthropic):</strong> the system prompt is a
 * <em>top-level</em> {@code system} field (not a message), the user prompt is the single
 * {@code messages:[{role:user}]} entry, and {@code max_tokens} is <em>required</em>. Auth header is
 * {@code x-api-key} plus the {@code anthropic-version} header. Response text is
 * {@code content[0].text}.
 *
 * <p>Constructed by {@link LlmClientFactory} — not a Spring component. The configured
 * {@code model} is authoritative (the provider, not the stage, owns model choice);
 * {@link LlmRequest#model()} is used only as a fallback when no model is configured.
 *
 * <p><strong>Security:</strong> the key value is never stored in a field — it is resolved through a
 * supplier at call time and used only for the outbound header; never logged, never in an exception
 * message. Transport resilience + safe logging live in {@link LlmHttp}.
 */
public final class AnthropicLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(AnthropicLlmClient.class);

    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final int MAX_TOKENS = 1024;
    private static final int MAX_TRANSPORT_RETRIES = 3;

    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final String endpoint;
    private final String model;
    private final Supplier<String> apiKeySupplier;
    private final Sleeper sleeper;

    public AnthropicLlmClient(
            ObjectMapper objectMapper,
            RestClient restClient,
            String endpoint,
            String model,
            Supplier<String> apiKeySupplier,
            Sleeper sleeper) {
        this.objectMapper = objectMapper;
        this.restClient = restClient;
        this.endpoint = endpoint;
        this.model = model;
        this.apiKeySupplier = apiKeySupplier;
        this.sleeper = sleeper;
    }

    static RestClient defaultRestClient() {
        return LlmHttp.defaultRestClient(Duration.ofSeconds(5), Duration.ofSeconds(30));
    }

    @Override
    public LlmResponse complete(LlmRequest request) {
        String apiKey = requireApiKey(); // resolved at call time; never stored as a field
        String wireModel = (model != null && !model.isBlank()) ? model : request.model();
        String body = buildBody(request, wireModel);

        log.info("llm_request provider=anthropic model={} system_len={} user_len={}",
                wireModel,
                request.systemPrompt() != null ? request.systemPrompt().length() : 0,
                request.userPrompt().length());

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("x-api-key", apiKey);
        headers.put("anthropic-version", ANTHROPIC_VERSION);
        headers.put("content-type", "application/json");

        String responseBody = LlmHttp.post(
                restClient, "anthropic", endpoint, headers, body, MAX_TRANSPORT_RETRIES, sleeper);

        LlmResponse response = parseResponse(responseBody);
        log.info("llm_response provider=anthropic response_len={}", response.text().length());
        return response;
    }

    private String buildBody(LlmRequest request, String wireModel) {
        try {
            var messages = objectMapper.createArrayNode()
                    .add(objectMapper.createObjectNode()
                            .put("role", "user")
                            .put("content", request.userPrompt()));

            var body = objectMapper.createObjectNode()
                    .put("model", wireModel)
                    .put("max_tokens", MAX_TOKENS);

            if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
                body.put("system", request.systemPrompt());
            }
            body.set("messages", messages);

            return objectMapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new LlmException("Failed to serialize Anthropic request", e);
        }
    }

    private LlmResponse parseResponse(String responseBody) {
        try {
            JsonNode content = objectMapper.readTree(responseBody).path("content");
            if (content.isArray() && content.size() > 0) {
                return new LlmResponse(content.get(0).path("text").asText());
            }
            throw new LlmException("Anthropic response missing content array");
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException("Failed to parse Anthropic response", e);
        }
    }

    private String requireApiKey() {
        String key = apiKeySupplier.get();
        if (key == null || key.isBlank()) {
            throw new IllegalStateException(
                    "ANTHROPIC_API_KEY environment variable is required but not set");
        }
        return key;
    }
}
