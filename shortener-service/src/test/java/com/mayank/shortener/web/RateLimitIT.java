package com.mayank.shortener.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Rate limiting on POST /shorten. Capacity is lowered to 3 so the N+1 request
 * deterministically trips the limit within the test window (greedy refill adds
 * ~nothing over a few milliseconds).
 */
@SpringBootTest(properties = {
        "shortener.cache.enabled=false",
        "shortener.rate-limit.enabled=true",
        "shortener.rate-limit.capacity=3",
        "shortener.rate-limit.period=1m"})
@AutoConfigureMockMvc
@Testcontainers
class RateLimitIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    private MockMvc mockMvc;

    @Test
    void requestsBeyondTheLimitGet429WithRetryAfter() throws Exception {
        String body = "{\"url\":\"https://example.com/rate-limited\"}";

        // First `capacity` requests succeed (same IP → same bucket; same URL → idempotent).
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(post("/api/v1/shorten")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().is2xxSuccessful());
        }

        // The next request exceeds the quota.
        mockMvc.perform(post("/api/v1/shorten")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, matchesPattern("\\d+")))
                .andExpect(jsonPath("$.errorCode").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.status").value(429));
    }
}
