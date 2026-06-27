package com.mayank.orchestrator.infrastructure.llm;

import com.mayank.orchestrator.engine.governance.Sleeper;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * Shared HTTP transport for the LLM adapters (used by {@link AnthropicLlmClient} and
 * {@link OpenAiCompatibleLlmClient}). Centralises the resilience + security rules so both providers
 * behave identically and there is exactly one place that touches headers:
 *
 * <ul>
 *   <li>Bounded retries with exponential back-off on 5xx / IO; <strong>4xx is never retried</strong>
 *       (permanent: bad request or auth).
 *   <li>Any failure becomes a typed {@link LlmException} — a raw provider 5xx never escapes.
 *   <li>Logs carry only the provider name, attempt, and (on error) status/type — never the API key
 *       (passed in {@code headers}) and never the request/response body.
 * </ul>
 */
final class LlmHttp {

    private static final Logger log = LoggerFactory.getLogger(LlmHttp.class);

    private LlmHttp() {}

    /** A RestClient with explicit connect/read timeouts (per-provider transport timeout). */
    static RestClient defaultRestClient(Duration connectTimeout, Duration readTimeout) {
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        return RestClient.builder().requestFactory(factory).build();
    }

    /**
     * POSTs {@code jsonBody} to {@code url} with {@code headers}, retrying transient failures.
     * Returns the raw response body; throws {@link LlmException} on a 4xx, an empty body, or
     * exhausted retries.
     */
    static String post(
            RestClient client,
            String provider,
            String url,
            Map<String, String> headers,
            String jsonBody,
            int maxAttempts,
            Sleeper sleeper) {

        Exception last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                log.info("llm_transport provider={} attempt={} of={}", provider, attempt, maxAttempts);
                RestClient.RequestBodySpec spec = client.post().uri(url);
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    spec = spec.header(h.getKey(), h.getValue());
                }
                String body = spec.body(jsonBody).retrieve().body(String.class);
                if (body == null) {
                    throw new LlmException("LLM provider " + provider + " returned an empty body");
                }
                return body;

            } catch (HttpClientErrorException e) {
                // 4xx: permanent. Status only — the cause carries the raw body, which must not leak.
                throw new LlmException(
                        "LLM provider " + provider + " rejected request with status "
                                + e.getStatusCode().value());

            } catch (LlmException e) {
                throw e;

            } catch (Exception e) {
                last = e;
                log.warn("llm_transport_error provider={} attempt={} of={} type={}",
                        provider, attempt, maxAttempts, e.getClass().getSimpleName());
                if (attempt < maxAttempts) {
                    sleeper.sleep(Duration.ofMillis(1000L << (attempt - 1)));
                }
            }
        }
        throw new LlmException(
                "LLM provider " + provider + " failed after " + maxAttempts + " transport attempts",
                last);
    }
}
