package com.mayank.shortener.web;

import com.mayank.shortener.analytics.ClickAnalyticsRecorder;
import com.mayank.shortener.analytics.ClickEventSink;
import com.mayank.shortener.domain.UrlHashes;
import com.mayank.shortener.repository.UrlEntity;
import com.mayank.shortener.repository.UrlWriter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Proves click recording is off the redirect's critical path, deterministically
 * (latches, not sleeps). The {@link ClickEventSink} is mocked to <em>block</em>,
 * simulating a stuck/slow analytics sink.
 *
 * <p>A tiny queue capacity (2) also lets us prove the reject (drop-newest)
 * overflow policy without flooding.
 */
@SpringBootTest(properties = {
        "shortener.cache.enabled=false",
        "shortener.analytics.queue-capacity=2"})
@AutoConfigureMockMvc
@Testcontainers
class RedirectAnalyticsDecouplingIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UrlWriter writer;

    @Autowired
    private ClickAnalyticsRecorder recorder;

    @MockBean
    private ClickEventSink sink;

    @Test
    void slowAnalyticsSinkDoesNotDelayRedirect() throws Exception {
        CountDownLatch sinkEntered = new CountDownLatch(1);
        CountDownLatch releaseSink = new CountDownLatch(1);
        doAnswer(invocation -> {
            sinkEntered.countDown();
            releaseSink.await(); // block the worker thread inside the sink
            return null;
        }).when(sink).accept(any());

        String code = insert("https://example.com/decoupled");
        try {
            // Redirect returns even though the worker is about to block in the sink.
            mockMvc.perform(get("/" + code)).andExpect(status().isFound());

            // The worker is now stuck inside the sink (off the request thread)...
            assertThat(sinkEntered.await(5, TimeUnit.SECONDS))
                    .as("worker should process the click off the request thread")
                    .isTrue();

            // ...yet a further redirect still returns immediately. If recording were
            // on the critical path, this would block on releaseSink and time out.
            mockMvc.perform(get("/" + code)).andExpect(status().isFound());
        } finally {
            releaseSink.countDown();
        }
    }

    @Test
    void queueOverflowDropsEventsButRedirectsStillSucceed() throws Exception {
        CountDownLatch sinkEntered = new CountDownLatch(1);
        CountDownLatch releaseSink = new CountDownLatch(1);
        doAnswer(invocation -> {
            sinkEntered.countDown();
            releaseSink.await();
            return null;
        }).when(sink).accept(any());

        long droppedBefore = recorder.droppedCount();
        String code = insert("https://example.com/overflow");
        try {
            // First redirect occupies the single worker (which then blocks).
            mockMvc.perform(get("/" + code)).andExpect(status().isFound());
            assertThat(sinkEntered.await(5, TimeUnit.SECONDS)).isTrue();

            // With the worker blocked and capacity 2, further clicks overflow:
            // 2 queue, the rest are rejected — but every redirect still succeeds.
            for (int i = 0; i < 5; i++) {
                mockMvc.perform(get("/" + code)).andExpect(status().isFound());
            }

            // Expect ~3 drops (5 submissions − 2 queue slots); assert at least one.
            assertThat(recorder.droppedCount() - droppedBefore)
                    .as("full queue must drop newest events, not block the redirect")
                    .isGreaterThanOrEqualTo(1);
        } finally {
            releaseSink.countDown();
        }
    }

    private String insert(String url) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return writer.insert(UrlEntity.forGeneratedCode(url, UrlHashes.sha256Hex(url), now, null))
                .getShortCode();
    }
}
