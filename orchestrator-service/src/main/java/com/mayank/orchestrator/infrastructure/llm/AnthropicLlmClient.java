package com.mayank.orchestrator.infrastructure.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.llm.LlmRequest;
import com.mayank.orchestrator.engine.llm.LlmResponse;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * Calls the Anthropic Messages API via Spring RestClient.
 *
 * <p><strong>Security invariants (non-negotiable):</strong>
 * <ul>
 *   <li>The key <em>value</em> is never held in a field — it is resolved at call time through an
 *       injected supplier (default: the {@code ANTHROPIC_API_KEY} env var) and used only for the
 *       outbound header. Never logged, never placed in an exception message.
 *   <li>Logs record only model name, prompt lengths, and response length.
 *   <li>On a 4xx the response body is discarded (no cause chained) so it cannot leak via logs.
 * </ul>
 *
 * <p><strong>Transport resilience:</strong> up to {@value #MAX_TRANSPORT_RETRIES} attempts with
 * exponential back-off (1 s, 2 s). 4xx responses are not retried — they indicate a bad request or
 * auth failure, both of which are permanent. Only the engine's {@code RetryPolicy} (driven by
 * {@code RetryableException}) drives semantic retries; this class handles only transport errors.
 */
@Component
public class AnthropicLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(AnthropicLlmClient.class);

    private static final String API_URL = "https://api.anthropic.com/v1/messages";
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final int MAX_TOKENS = 1024;
    private static final int MAX_TRANSPORT_RETRIES = 3;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String apiUrl;
    private final Supplier<String> apiKeySupplier;
    private final Sleeper sleeper;

    /** Production wiring: HTTPS endpoint, key from {@code ANTHROPIC_API_KEY}, real back-off. */
    public AnthropicLlmClient(ObjectMapper objectMapper) {
        this(
                objectMapper,
                defaultRestClient(),
                API_URL,
                () -> System.getenv("ANTHROPIC_API_KEY"),
                Sleeper.real());
    }

    /**
     * Test/advanced seam: the endpoint, key provider, HTTP client, and back-off are all injectable
     * so the transport can be exercised against a local mock without network or a real key.
     */
    AnthropicLlmClient(
            ObjectMapper objectMapper,
            RestClient restClient,
            String apiUrl,
            Supplier<String> apiKeySupplier,
            Sleeper sleeper) {
        this.objectMapper = objectMapper;
        this.restClient = restClient;
        this.apiUrl = apiUrl;
        this.apiKeySupplier = apiKeySupplier;
        this.sleeper = sleeper;
    }

    private static RestClient defaultRestClient() {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(30));
        return RestClient.builder()
                .requestFactory(factory)
                .build();
    }

    @Override
    public LlmResponse complete(LlmRequest request) {
        // Key resolved at call time — never stored as a key field, only behind a supplier
        String apiKey = requireApiKey();
        String requestBody = buildBody(request);

        Exception lastException = null;
        for (int attempt = 1; attempt <= MAX_TRANSPORT_RETRIES; attempt++) {
            try {
                log.info("llm_request model={} system_len={} user_len={} attempt={}",
                        request.model(),
                        request.systemPrompt() != null ? request.systemPrompt().length() : 0,
                        request.userPrompt().length(),
                        attempt);

                String responseBody = restClient.post()
                        .uri(apiUrl)
                        .header("x-api-key", apiKey)
                        .header("anthropic-version", ANTHROPIC_VERSION)
                        .header("content-type", "application/json")
                        .body(requestBody)
                        .retrieve()
                        .body(String.class);

                if (responseBody == null) {
                    throw new LlmTransportException("LLM API returned empty body");
                }

                LlmResponse response = parseResponse(responseBody);
                log.info("llm_response model={} response_len={}", request.model(), response.text().length());
                return response;

            } catch (HttpClientErrorException e) {
                // 4xx — bad request or auth error; do not retry.
                // Status code only: the cause is intentionally dropped because its message carries
                // the raw response body, which must never propagate into our logs/exception chain.
                throw new LlmTransportException(
                        "LLM API rejected request with status " + e.getStatusCode().value());

            } catch (LlmTransportException e) {
                throw e;

            } catch (Exception e) {
                lastException = e;
                log.warn("llm_transport_error attempt={} of={} type={}",
                        attempt, MAX_TRANSPORT_RETRIES, e.getClass().getSimpleName());
                if (attempt < MAX_TRANSPORT_RETRIES) {
                    sleeper.sleep(Duration.ofMillis(1000L << (attempt - 1)));
                }
            }
        }

        throw new LlmTransportException(
                "LLM call failed after " + MAX_TRANSPORT_RETRIES + " transport attempts", lastException);
    }

    private String buildBody(LlmRequest request) {
        try {
            var messages = objectMapper.createArrayNode()
                    .add(objectMapper.createObjectNode()
                            .put("role", "user")
                            .put("content", request.userPrompt()));

            var body = objectMapper.createObjectNode()
                    .put("model", request.model())
                    .put("max_tokens", MAX_TOKENS);

            if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
                body.put("system", request.systemPrompt());
            }
            body.set("messages", messages);

            return objectMapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new LlmTransportException("Failed to serialize LLM request", e);
        }
    }

    private LlmResponse parseResponse(String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode contentArray = root.path("content");
            if (contentArray.isArray() && contentArray.size() > 0) {
                String text = contentArray.get(0).path("text").asText();
                return new LlmResponse(text);
            }
            throw new LlmTransportException("LLM response missing content array");
        } catch (LlmTransportException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmTransportException("Failed to parse LLM response", e);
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
