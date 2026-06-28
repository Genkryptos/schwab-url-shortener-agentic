package com.mayank.shortener.web;

import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.mayank.shortener.domain.ManagementToken;
import com.mayank.shortener.domain.UrlHashes;
import com.mayank.shortener.repository.UrlEntity;
import com.mayank.shortener.repository.UrlRepository;
import com.mayank.shortener.repository.UrlWriter;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Cache behaviour against a real Redis + Postgres: a second redirect is served
 * from cache (no DB hit), and delete evicts so the code stops resolving.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class RedirectCacheIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Container
    static final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UrlWriter writer;

    @SpyBean
    private UrlRepository repository;

    @BeforeEach
    void cleanUp() {
        repository.deleteAll();
    }

    @Test
    void secondRedirectIsServedFromCache_noSecondDbLookup() throws Exception {
        String code = insert("https://example.com/cache-hit");

        mockMvc.perform(get("/" + code)).andExpect(status().isFound()); // miss → DB → populate
        mockMvc.perform(get("/" + code)).andExpect(status().isFound()); // hit → no DB

        verify(repository, times(1)).findByShortCode(code);
    }

    @Test
    void softDeleteViaEndpointEvictsCache_soCodeStopsRedirecting() throws Exception {
        String code = insert("https://example.com/to-delete");

        mockMvc.perform(get("/" + code)).andExpect(status().isFound()); // populate cache

        mockMvc.perform(delete("/api/v1/urls/" + code).header("X-Management-Token", SEED_TOKEN))
                .andExpect(status().isNoContent());

        // If eviction failed, the cached entry would still 302; it must now be Gone
        // (the cache was evicted and the DB row is inactive).
        mockMvc.perform(get("/" + code)).andExpect(status().isGone());
    }

    private static final String SEED_TOKEN = "seed-mgmt-token";

    private String insert(String url) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UrlEntity entity = UrlEntity.forGeneratedCode(url, UrlHashes.sha256Hex(url), now, null);
        entity.assignManagementTokenHash(ManagementToken.hash(SEED_TOKEN));
        return writer.insert(entity).getShortCode();
    }
}
