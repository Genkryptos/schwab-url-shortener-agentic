package com.mayank.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mayank.shortener.domain.ManagementToken;
import com.mayank.shortener.domain.UrlHashes;
import com.mayank.shortener.repository.UrlEntity;
import com.mayank.shortener.repository.UrlRepository;
import com.mayank.shortener.repository.UrlWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Deterministic concurrency test: {@value #THREADS} threads, released by one latch,
 * redirect the same hot code at once against real Postgres + Redis. No external
 * load tool, no sleeps — threads are gated by a {@link CountDownLatch} and we wait
 * on {@link Future#get} and Awaitility conditions.
 *
 * <p>Asserts: (1) zero errors, every redirect 302; (2) cache-aside does not
 * duplicate-load or thrash — once the cache is warm, the contended burst hits no
 * DB lookup at all (repository spy); (3) click accounting is eventually consistent
 * with the documented async model — every click lands exactly once after the queue
 * drains.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class RedirectConcurrencyIT {

    private static final int THREADS = 50;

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

    @LocalServerPort
    private int port;

    @Autowired
    private UrlWriter writer;

    @Autowired
    private ObjectMapper objectMapper;

    @SpyBean
    private UrlRepository repository;

    @Test
    void concurrentRedirectsForOneHotCode_areConsistentAndCacheStable() throws Exception {
        HttpClient client = HttpClient.newHttpClient(); // default: does NOT follow redirects
        String code = insertHotUrl("https://example.com/hot");
        HttpRequest redirectRequest = HttpRequest.newBuilder(URI.create(base() + "/" + code)).GET().build();

        // Warm the cache (1 click), then forget the cold DB lookup it caused.
        assertThat(client.send(redirectRequest, HttpResponse.BodyHandlers.discarding()).statusCode())
                .isEqualTo(302);
        clearInvocations(repository);

        // Fire THREADS redirects simultaneously.
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch go = new CountDownLatch(1);
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger errors = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < THREADS; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    go.await();
                    statuses.add(client.send(redirectRequest, HttpResponse.BodyHandlers.discarding())
                            .statusCode());
                } catch (Exception e) {
                    errors.incrementAndGet();
                }
            }));
        }

        assertThat(ready.await(10, TimeUnit.SECONDS)).as("all threads parked at the gate").isTrue();
        go.countDown(); // release the herd
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS); // deterministic join, no sleep
        }
        pool.shutdownNow();

        // (1) zero errors; every redirect succeeded with 302
        assertThat(errors.get()).isZero();
        assertThat(statuses).hasSize(THREADS).allMatch(s -> s == 302);

        // (2) cache-aside is stable under contention: a warm hot code is served
        //     entirely from cache — no duplicate DB load, no thrash.
        verify(repository, never()).findByShortCode(code);

        // (3) async click accounting is eventually consistent: warm-up + THREADS,
        //     each counted exactly once after the queue drains.
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(clickCount(code)).isEqualTo(THREADS + 1));
    }

    private static final String SEED_TOKEN = "seed-mgmt-token";

    private String insertHotUrl(String url) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UrlEntity entity = UrlEntity.forGeneratedCode(url, UrlHashes.sha256Hex(url), now, null);
        entity.assignManagementTokenHash(ManagementToken.hash(SEED_TOKEN));
        return writer.insert(entity).getShortCode();
    }

    private long clickCount(String code) throws Exception {
        HttpResponse<String> resp = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(base() + "/api/v1/urls/" + code + "/stats"))
                        .header("X-Management-Token", SEED_TOKEN).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return objectMapper.readTree(resp.body()).get("clickCount").asLong();
    }

    private String base() {
        return "http://localhost:" + port;
    }
}
