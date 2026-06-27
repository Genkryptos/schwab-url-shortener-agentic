package com.mayank.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Production-hardening acceptance: OpenAPI/Swagger served with examples + error
 * schema, custom metrics at /actuator/prometheus, and a correlation id on the
 * response and on every log line.
 */
@SpringBootTest(properties = "shortener.cache.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class ObservabilityIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    private MockMvc mockMvc;

    @Test
    void openApiSpecDocumentsEndpointsExamplesAndErrorSchema() throws Exception {
        String spec = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(spec).contains("/api/v1/shorten");
        assertThat(spec).contains("/api/v1/urls/{code}/stats");
        assertThat(spec).contains("ErrorResponse");   // error schema present
        assertThat(spec).contains("RATE_LIMITED");     // a documented example
    }

    @Test
    void swaggerUiIsServed() throws Exception {
        mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
    }

    @Test
    void customMetricsAreVisibleAtPrometheus() throws Exception {
        // Exercise create + redirect so the lazily-registered create counter appears.
        MvcResult created = mockMvc.perform(post("/api/v1/shorten")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/metrics\"}"))
                .andExpect(status().isCreated()).andReturn();
        String shortUrl = created.getResponse().getContentAsString();
        String code = shortUrl.replaceAll(".*\"shortCode\":\"([^\"]+)\".*", "$1");
        mockMvc.perform(get("/" + code)).andExpect(status().isFound());

        String metrics = mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(metrics).contains("shortener_shorten_requests_total");
        assertThat(metrics).contains("shortener_redirect_latency_seconds");
        assertThat(metrics).contains("shortener_cache_redirect_total");
        assertThat(metrics).contains("shortener_ratelimit_rejected_total");
        assertThat(metrics).contains("quantile=\"0.95\""); // redirect latency percentiles
    }

    @Test
    void responseCarriesGeneratedCorrelationId() throws Exception {
        mockMvc.perform(get("/api/v1/urls/none/stats"))
                .andExpect(header().exists("X-Correlation-Id"));
    }

    @Test
    void inboundCorrelationIdIsEchoed() throws Exception {
        mockMvc.perform(get("/api/v1/urls/none/stats").header("X-Correlation-Id", "trace-abc-123"))
                .andExpect(header().string("X-Correlation-Id", "trace-abc-123"));
    }

    @Test
    void logLinesCarryCorrelationIdInMdc() throws Exception {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try {
            // An SSRF-rejected create logs a WARN from the global handler within the request.
            mockMvc.perform(post("/api/v1/shorten")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"url\":\"http://127.0.0.1/\"}"))
                    .andExpect(status().isBadRequest());

            boolean someLogHadCorrelationId = appender.list.stream()
                    .anyMatch(event -> event.getMDCPropertyMap().containsKey("correlationId"));
            assertThat(someLogHadCorrelationId)
                    .as("log lines emitted during a request must carry the correlation id")
                    .isTrue();
        } finally {
            root.detachAppender(appender);
        }
    }
}
