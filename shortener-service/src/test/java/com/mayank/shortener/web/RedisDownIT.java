package com.mayank.shortener.web;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mayank.shortener.cache.RedisRedirectCache;
import com.mayank.shortener.domain.UrlHashes;
import com.mayank.shortener.repository.UrlEntity;
import com.mayank.shortener.repository.UrlRepository;
import com.mayank.shortener.repository.UrlWriter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Resilience: Redis is started so the connection factory binds to a real port,
 * then <strong>stopped</strong> before the tests run — every cache call hits a
 * genuinely refused connection (not a mock). Redirects must still succeed from the
 * DB (never 5xx), and the outage must be logged at WARN exactly once, not per
 * request.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class RedisDownIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Container
    static final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

    // Captured while Redis is up, then pointed at after it is stopped, so the
    // context binds to a real-but-now-refused endpoint.
    private static String redisHost;
    private static int redisPort;

    @BeforeAll
    static void takeRedisDown() {
        // Runs after Testcontainers starts the container but before the Spring
        // context loads (which is when @DynamicPropertySource is evaluated).
        redisHost = redis.getHost();
        redisPort = redis.getMappedPort(6379);
        redis.stop();
    }

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> redisHost);
        registry.add("spring.data.redis.port", () -> redisPort);
        // Fail fast instead of waiting on the dead endpoint.
        registry.add("spring.data.redis.timeout", () -> "250ms");
        registry.add("spring.data.redis.connect-timeout", () -> "250ms");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UrlWriter writer;

    @Autowired
    private UrlRepository repository;

    @Test
    void redirectStillWorksFromDb_andWarnsOnce() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String url = "https://example.com/resilient";
        String code = writer.insert(
                UrlEntity.forGeneratedCode(url, UrlHashes.sha256Hex(url), now, null)).getShortCode();

        ListAppender<ILoggingEvent> logs = attachAppender();

        // Two redirects while Redis is down: each must serve from the DB, no 5xx.
        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound());
        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound());

        long warnings = logs.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .count();
        assertThat(warnings)
                .as("Redis outage should be logged once, not per request")
                .isEqualTo(1);

        assertThat(repository.findByShortCode(code)).isPresent(); // DB is the source of truth
    }

    private static ListAppender<ILoggingEvent> attachAppender() {
        Logger cacheLogger = (Logger) LoggerFactory.getLogger(RedisRedirectCache.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        cacheLogger.addAppender(appender);
        return appender;
    }
}
