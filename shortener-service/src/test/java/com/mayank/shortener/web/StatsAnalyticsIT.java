package com.mayank.shortener.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mayank.shortener.domain.UrlHashes;
import com.mayank.shortener.repository.UrlEntity;
import com.mayank.shortener.repository.UrlWriter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Stats reflect clicks once the async analytics path drains. Cache disabled so the
 * redirect path is purely DB → analytics; real (DB) sink so writes actually land.
 */
@SpringBootTest(properties = "shortener.cache.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class StatsAnalyticsIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UrlWriter writer;

    @Test
    void statsReflectClicksAfterAsyncDrains() throws Exception {
        String referrer = "https://news.example/article";
        String code = insert("https://example.com/popular");

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/" + code).header(HttpHeaders.REFERER, referrer))
                    .andExpect(status().isFound());
        }

        // Deterministic drain: poll the stats endpoint until the async writes land.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                mockMvc.perform(get("/api/v1/urls/" + code + "/stats"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.clickCount").value(3)));

        JsonNode stats = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/urls/" + code + "/stats"))
                        .andReturn().getResponse().getContentAsString());

        assertThat(stats.get("clickCount").asLong()).isEqualTo(3);
        assertThat(stats.hasNonNull("lastAccessedAt")).isTrue();
        assertThat(stats.hasNonNull("createdAt")).isTrue();
        assertThat(stats.get("topReferrers")).hasSize(1);
        assertThat(stats.get("topReferrers").get(0).get("referrer").asText()).isEqualTo(referrer);
        assertThat(stats.get("topReferrers").get(0).get("count").asLong()).isEqualTo(3);
    }

    @Test
    void statsForUnknownCodeReturns404() throws Exception {
        mockMvc.perform(get("/api/v1/urls/missing1/stats"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("NOT_FOUND"));
    }

    private String insert(String url) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return writer.insert(UrlEntity.forGeneratedCode(url, UrlHashes.sha256Hex(url), now, null))
                .getShortCode();
    }
}
