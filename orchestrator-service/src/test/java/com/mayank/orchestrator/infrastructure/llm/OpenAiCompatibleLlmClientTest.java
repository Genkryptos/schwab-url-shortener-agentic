package com.mayank.orchestrator.infrastructure.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.llm.LlmRequest;
import com.mayank.orchestrator.engine.llm.LlmResponse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/** Transport + schema + security tests for the OpenAI-compatible adapter (openai + openrouter). */
class OpenAiCompatibleLlmClientTest {

    private static final String KEY = "test-openai-key-DO-NOT-LOG";
    private static final String SUCCESS_BODY =
            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hi from gpt\"}}]}";

    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void startServer(HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", handler);
        server.start();
    }

    private String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort() + "/v1";
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    // ── request shape + auth + response mapping (openai, no OpenRouter headers) ──

    @Test
    void complete_postsOpenAiChatSchema_withBearerAuth_andMapsChoice() throws IOException {
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> referer = new AtomicReference<>();
        AtomicReference<String> bodyJson = new AtomicReference<>();
        startServer(ex -> {
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            referer.set(ex.getRequestHeaders().getFirst("HTTP-Referer"));
            bodyJson.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(ex, 200, SUCCESS_BODY);
        });

        var client = new OpenAiCompatibleLlmClient(
                mapper, RestClient.create(), baseUrl(), "gpt-4o-mini",
                () -> KEY, null, null, Sleeper.noOp());

        LlmResponse response = client.complete(new LlmRequest("ignored-model", "sys", "usr"));

        assertThat(response.text()).isEqualTo("hi from gpt");
        assertThat(auth.get()).isEqualTo("Bearer " + KEY);
        assertThat(referer.get()).isNull(); // no OpenRouter headers for plain openai

        // Body: system + user as message roles; configured model wins over the request's model.
        JsonNode body = mapper.readTree(bodyJson.get());
        assertThat(body.path("model").asText()).isEqualTo("gpt-4o-mini");
        JsonNode messages = body.path("messages");
        assertThat(messages.get(0).path("role").asText()).isEqualTo("system");
        assertThat(messages.get(0).path("content").asText()).isEqualTo("sys");
        assertThat(messages.get(1).path("role").asText()).isEqualTo("user");
        assertThat(messages.get(1).path("content").asText()).isEqualTo("usr");
        assertThat(body.path("max_tokens").isInt()).isTrue();
    }

    @Test
    void complete_noSystemPrompt_sendsOnlyUserMessage() throws IOException {
        AtomicReference<String> bodyJson = new AtomicReference<>();
        startServer(ex -> {
            bodyJson.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(ex, 200, SUCCESS_BODY);
        });

        new OpenAiCompatibleLlmClient(mapper, RestClient.create(), baseUrl(), "gpt-4o-mini",
                () -> KEY, null, null, Sleeper.noOp())
                .complete(new LlmRequest("m", null, "usr"));

        JsonNode messages = mapper.readTree(bodyJson.get()).path("messages");
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).path("role").asText()).isEqualTo("user");
    }

    // ── OpenRouter optional ranking headers ─────────────────────────────────────

    @Test
    void complete_openRouterHeaders_sentWhenConfigured() throws IOException {
        AtomicReference<String> referer = new AtomicReference<>();
        AtomicReference<String> title = new AtomicReference<>();
        startServer(ex -> {
            referer.set(ex.getRequestHeaders().getFirst("HTTP-Referer"));
            title.set(ex.getRequestHeaders().getFirst("X-Title"));
            ex.getRequestBody().readAllBytes();
            respond(ex, 200, SUCCESS_BODY);
        });

        new OpenAiCompatibleLlmClient(mapper, RestClient.create(), baseUrl(), "openai/gpt-4o-mini",
                () -> KEY, "https://my.app", "My App", Sleeper.noOp())
                .complete(new LlmRequest("m", "sys", "usr"));

        assertThat(referer.get()).isEqualTo("https://my.app");
        assertThat(title.get()).isEqualTo("My App");
    }

    // ── resilience ──────────────────────────────────────────────────────────────

    @Test
    void complete_clientError_throwsLlmException_notRetried_noBodyLeak() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        startServer(ex -> {
            hits.incrementAndGet();
            ex.getRequestBody().readAllBytes();
            respond(ex, 400, "{\"error\":\"LEAKED_BODY_SENTINEL\"}");
        });

        var client = new OpenAiCompatibleLlmClient(mapper, RestClient.create(), baseUrl(),
                "gpt-4o-mini", () -> KEY, null, null, Sleeper.noOp());

        assertThatThrownBy(() -> client.complete(new LlmRequest("m", null, "usr")))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("400")
                .extracting(t -> t.getMessage() + " | " + String.valueOf(t.getCause()))
                .satisfies(s -> assertThat((String) s).doesNotContain("LEAKED_BODY_SENTINEL"));
        assertThat(hits.get()).isEqualTo(1);
    }

    @Test
    void complete_serverError_retried_thenSucceeds() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        startServer(ex -> {
            ex.getRequestBody().readAllBytes();
            if (hits.incrementAndGet() < 3) {
                respond(ex, 503, "{\"error\":\"overloaded\"}");
            } else {
                respond(ex, 200, SUCCESS_BODY);
            }
        });

        LlmResponse response = new OpenAiCompatibleLlmClient(mapper, RestClient.create(), baseUrl(),
                "gpt-4o-mini", () -> KEY, null, null, Sleeper.noOp())
                .complete(new LlmRequest("m", null, "usr"));

        assertThat(response.text()).isEqualTo("hi from gpt");
        assertThat(hits.get()).isEqualTo(3);
    }
}
