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
 * Adapter for any OpenAI-compatible chat API: {@code POST {baseUrl}/chat/completions}. Used by both
 * the {@code openai} and {@code openrouter} providers — they share this exact wire format and differ
 * only in config (base URL, key env var, and OpenRouter's optional ranking headers).
 *
 * <p><strong>Schema mapping (internal → OpenAI chat):</strong> the system prompt becomes a
 * {@code messages:[{role:system}]} entry (a message role, not a top-level field), followed by the
 * {@code {role:user}} entry; {@code model} and {@code max_tokens} are sent in the body. Auth header
 * is {@code Authorization: Bearer {key}}. Response text is {@code choices[0].message.content}.
 *
 * <p><strong>OpenRouter:</strong> if {@code httpReferer} / {@code xTitle} are configured they are
 * sent as the optional {@code HTTP-Referer} / {@code X-Title} ranking headers; otherwise omitted.
 *
 * <p><strong>Security:</strong> the key value is never stored in a field — resolved via a supplier at
 * call time, used only for the {@code Authorization} header; never logged, never in an exception
 * message. Transport resilience + safe logging live in {@link LlmHttp}.
 */
public final class OpenAiCompatibleLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleLlmClient.class);

    private static final int MAX_TOKENS = 1024;
    private static final int MAX_TRANSPORT_RETRIES = 3;

    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final String chatCompletionsUrl;
    private final String model;
    private final Supplier<String> apiKeySupplier;
    private final String httpReferer; // OpenRouter only; null/blank → omitted
    private final String xTitle; // OpenRouter only; null/blank → omitted
    private final Sleeper sleeper;

    public OpenAiCompatibleLlmClient(
            ObjectMapper objectMapper,
            RestClient restClient,
            String baseUrl,
            String model,
            Supplier<String> apiKeySupplier,
            String httpReferer,
            String xTitle,
            Sleeper sleeper) {
        this.objectMapper = objectMapper;
        this.restClient = restClient;
        this.chatCompletionsUrl = stripTrailingSlash(baseUrl) + "/chat/completions";
        this.model = model;
        this.apiKeySupplier = apiKeySupplier;
        this.httpReferer = httpReferer;
        this.xTitle = xTitle;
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

        log.info("llm_request provider=openai-compatible model={} system_len={} user_len={}",
                wireModel,
                request.systemPrompt() != null ? request.systemPrompt().length() : 0,
                request.userPrompt().length());

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + apiKey);
        headers.put("content-type", "application/json");
        if (httpReferer != null && !httpReferer.isBlank()) {
            headers.put("HTTP-Referer", httpReferer);
        }
        if (xTitle != null && !xTitle.isBlank()) {
            headers.put("X-Title", xTitle);
        }

        String responseBody = LlmHttp.post(restClient, "openai-compatible", chatCompletionsUrl,
                headers, body, MAX_TRANSPORT_RETRIES, sleeper);

        LlmResponse response = parseResponse(responseBody);
        log.info("llm_response provider=openai-compatible response_len={}", response.text().length());
        return response;
    }

    private String buildBody(LlmRequest request, String wireModel) {
        try {
            var messages = objectMapper.createArrayNode();
            if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
                messages.add(objectMapper.createObjectNode()
                        .put("role", "system")
                        .put("content", request.systemPrompt()));
            }
            messages.add(objectMapper.createObjectNode()
                    .put("role", "user")
                    .put("content", request.userPrompt()));

            var body = objectMapper.createObjectNode()
                    .put("model", wireModel)
                    .put("max_tokens", MAX_TOKENS);
            body.set("messages", messages);

            return objectMapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new LlmException("Failed to serialize OpenAI-compatible request", e);
        }
    }

    private LlmResponse parseResponse(String responseBody) {
        try {
            JsonNode choices = objectMapper.readTree(responseBody).path("choices");
            if (choices.isArray() && choices.size() > 0) {
                return new LlmResponse(choices.get(0).path("message").path("content").asText());
            }
            throw new LlmException("OpenAI-compatible response missing choices array");
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException("Failed to parse OpenAI-compatible response", e);
        }
    }

    private String requireApiKey() {
        String key = apiKeySupplier.get();
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("API key is required but not set");
        }
        return key;
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
