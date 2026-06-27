package com.mayank.shortener.web;

import com.mayank.shortener.domain.UrlHashes;
import com.mayank.shortener.repository.UrlEntity;
import com.mayank.shortener.repository.UrlWriter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Cache-disabled profile ({@code shortener.cache.enabled=false}) → no-op cache,
 * no Redis at all. Redirects must still resolve, served entirely from the DB.
 */
@SpringBootTest(properties = "shortener.cache.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class RedisDisabledIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UrlWriter writer;

    @Test
    void redirectResolvesFromDbWithoutCache() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String url = "https://example.com/no-cache";
        String code = writer.insert(
                UrlEntity.forGeneratedCode(url, UrlHashes.sha256Hex(url), now, null)).getShortCode();

        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", url));
    }
}
