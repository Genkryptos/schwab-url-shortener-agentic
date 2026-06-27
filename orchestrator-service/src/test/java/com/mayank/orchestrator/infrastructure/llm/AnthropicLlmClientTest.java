package com.mayank.orchestrator.infrastructure.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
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
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;

/**
 * Transport + security tests for {@link AnthropicLlmClient}. Runs against an in-process
 * {@link HttpServer} mock — no network, no real key. Directly verifies the P2.6 [GATE]:
 * env-only key handling and that the key never reaches logs or exception messages.
 */
class AnthropicLlmClientTest {

    // Deliberately NOT shaped like a real Anthropic key (no sk-ant- prefix) so secret scanners
    // never flag this fixture; the test only checks this exact value is sent and never logged.
    private static final String TEST_KEY = "test-fake-key-DO-NOT-LOG-0123456789";
    private static final String SUCCESS_BODY =
            "{\"content\":[{\"type\":\"text\",\"text\":\"hello from claude\"}]}";

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private AnthropicLlmClient clientFor(String path) {
        return new AnthropicLlmClient(
                new ObjectMapper(),
                RestClient.create(),
                "http://localhost:" + server.getAddress().getPort() + path,
                "claude-opus-4-8",
                () -> TEST_KEY,
                Sleeper.noOp());
    }

    private void startServer(String path, HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(path, handler);
        server.start();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void drain(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
    }

    // ── happy path: key header is sent, content is parsed ──────────────────────

    @Test
    void complete_sendsApiKeyHeader_andParsesFirstTextBlock() throws IOException {
        AtomicReference<String> seenKey = new AtomicReference<>();
        AtomicReference<String> seenVersion = new AtomicReference<>();
        startServer("/v1/messages", exchange -> {
            seenKey.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            seenVersion.set(exchange.getRequestHeaders().getFirst("anthropic-version"));
            drain(exchange);
            respond(exchange, 200, SUCCESS_BODY);
        });

        LlmResponse response = clientFor("/v1/messages")
                .complete(new LlmRequest("claude-opus-4-8", "system", "user"));

        assertThat(response.text()).isEqualTo("hello from claude");
        assertThat(seenKey.get()).isEqualTo(TEST_KEY);
        assertThat(seenVersion.get()).isNotBlank();
    }

    // ── GATE: the key must never appear in logs ────────────────────────────────

    @Test
    void complete_neverLogsTheApiKey() throws IOException {
        startServer("/v1/messages", exchange -> {
            drain(exchange);
            respond(exchange, 200, SUCCESS_BODY);
        });

        Logger clientLogger = (Logger) LoggerFactory.getLogger(AnthropicLlmClient.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        clientLogger.addAppender(appender);
        try {
            clientFor("/v1/messages")
                    .complete(new LlmRequest("claude-opus-4-8", "system", "user"));
        } finally {
            clientLogger.detachAppender(appender);
        }

        assertThat(appender.list).isNotEmpty();
        assertThat(appender.list)
                .noneMatch(e -> e.getFormattedMessage().contains(TEST_KEY));
    }

    // ── GATE: missing key fails fast, without echoing any value ────────────────

    @Test
    void complete_missingKey_throwsIllegalState() throws IOException {
        startServer("/v1/messages", exchange -> {
            drain(exchange);
            respond(exchange, 200, SUCCESS_BODY);
        });

        AnthropicLlmClient client = new AnthropicLlmClient(
                new ObjectMapper(),
                RestClient.create(),
                "http://localhost:" + server.getAddress().getPort() + "/v1/messages",
                "claude-opus-4-8",
                () -> "",
                Sleeper.noOp());

        assertThatThrownBy(() -> client.complete(new LlmRequest("m", null, "user")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ANTHROPIC_API_KEY");
    }

    // ── 4xx: not retried, and the response body never leaks into the exception ──

    @Test
    void complete_clientError_notRetried_andBodyNotLeaked() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        String secretBody = "{\"error\":\"LEAKED_BODY_SENTINEL invalid x-api-key\"}";
        startServer("/v1/messages", exchange -> {
            hits.incrementAndGet();
            drain(exchange);
            respond(exchange, 401, secretBody);
        });

        AnthropicLlmClient client = clientFor("/v1/messages");

        assertThatThrownBy(() -> client.complete(new LlmRequest("m", null, "user")))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("401")
                .extracting(t -> t.getMessage() + " | " + String.valueOf(t.getCause()))
                .satisfies(s -> assertThat((String) s).doesNotContain("LEAKED_BODY_SENTINEL"));

        assertThat(hits.get()).isEqualTo(1); // 4xx is permanent — no retry
    }

    // ── 5xx: transport-retried, then succeeds ──────────────────────────────────

    @Test
    void complete_serverError_isRetried_thenSucceeds() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        startServer("/v1/messages", exchange -> {
            drain(exchange);
            if (hits.incrementAndGet() < 3) {
                respond(exchange, 503, "{\"error\":\"overloaded\"}");
            } else {
                respond(exchange, 200, SUCCESS_BODY);
            }
        });

        LlmResponse response = clientFor("/v1/messages")
                .complete(new LlmRequest("m", null, "user"));

        assertThat(response.text()).isEqualTo("hello from claude");
        assertThat(hits.get()).isEqualTo(3); // two failures + one success
    }
}
