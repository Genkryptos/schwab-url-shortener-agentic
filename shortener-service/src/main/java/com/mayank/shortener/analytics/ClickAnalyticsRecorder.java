package com.mayank.shortener.analytics;

import com.mayank.shortener.config.ShortenerProperties;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Records redirect clicks off the request's critical path.
 *
 * <h2>Mechanism</h2>
 * A {@link ThreadPoolTaskExecutor} with a single worker and an <b>explicit bounded
 * queue</b> ({@code shortener.analytics.queue-capacity}). The redirect thread only
 * submits a task (O(1), non-blocking) — the database write happens on the worker.
 * A single worker means counter updates serialize, avoiding row-lock contention.
 *
 * <h2>Overflow policy: reject (drop newest)</h2>
 * When the queue is full the executor rejects the submission (abort policy); we
 * catch it, count it, and move on — the redirect is never blocked or failed. We
 * drop the <em>incoming</em> event rather than evicting an older one: rejection is
 * a single atomic operation (no queue-mutation race), it sheds load
 * deterministically under sustained overload, and for click counts every event is
 * equal so newest-vs-oldest is immaterial. Drops are counted (and metered) so the
 * loss is observable.
 *
 * <h2>Failure / loss semantics</h2>
 * This is best-effort, in-memory buffering. On a hard crash (or shutdown past the
 * drain window) queued-but-unwritten events are lost. That is acceptable for
 * analytics. The durability upgrade — publishing to a log like Kafka instead of an
 * in-app queue — belongs at multi-instance scale and lives behind
 * {@link ClickEventSink}.
 */
@Component
public class ClickAnalyticsRecorder {

    private static final Logger log = LoggerFactory.getLogger(ClickAnalyticsRecorder.class);
    private static final int MAX_REFERRER_LENGTH = 512;

    private final ClickEventSink sink;
    private final Clock clock;
    private final int queueCapacity;
    private final AtomicLong recorded = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private ThreadPoolTaskExecutor executor;

    public ClickAnalyticsRecorder(ClickEventSink sink,
                                  Clock clock,
                                  ShortenerProperties properties,
                                  MeterRegistry meterRegistry) {
        this.sink = sink;
        this.clock = clock;
        this.queueCapacity = properties.analytics().queueCapacity();
        meterRegistry.gauge("shortener.analytics.clicks.recorded", recorded, AtomicLong::doubleValue);
        meterRegistry.gauge("shortener.analytics.clicks.dropped", dropped, AtomicLong::doubleValue);
    }

    @PostConstruct
    void start() {
        ThreadPoolTaskExecutor taskExecutor = new ThreadPoolTaskExecutor();
        taskExecutor.setCorePoolSize(1);
        taskExecutor.setMaxPoolSize(1);
        taskExecutor.setQueueCapacity(queueCapacity);
        taskExecutor.setThreadNamePrefix("click-analytics-");
        // Reject (drop-newest) when full: surfaces as RejectedExecutionException.
        taskExecutor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        // Best-effort drain on graceful shutdown; beyond this window events are lost.
        taskExecutor.setWaitForTasksToCompleteOnShutdown(true);
        taskExecutor.setAwaitTerminationSeconds(5);
        taskExecutor.initialize();
        this.executor = taskExecutor;
    }

    @PreDestroy
    void stop() {
        if (executor != null) {
            executor.shutdown();
        }
    }

    /**
     * Enqueue a click for asynchronous recording. Never blocks and never throws;
     * if the queue is full the event is dropped and counted.
     */
    public void record(String shortCode, String referrer) {
        ClickEvent event = new ClickEvent(shortCode, normalizeReferrer(referrer), clock.instant());
        try {
            executor.execute(() -> process(event));
            recorded.incrementAndGet();
        } catch (RejectedExecutionException rejected) {
            long total = dropped.incrementAndGet();
            if (total == 1 || total % 1000 == 0) {
                log.warn("Click-analytics queue full (capacity={}); dropping events — total dropped={}",
                        queueCapacity, total);
            }
        }
    }

    /** Submitted (enqueued) events; for tests/metrics. */
    public long recordedCount() {
        return recorded.get();
    }

    /** Events dropped due to a full queue; for tests/metrics. */
    public long droppedCount() {
        return dropped.get();
    }

    private void process(ClickEvent event) {
        try {
            sink.accept(event);
        } catch (RuntimeException e) {
            // A sink failure must not kill the worker; analytics is best-effort.
            log.warn("Failed to record click for {}", event.shortCode(), e);
        }
    }

    private static String normalizeReferrer(String referrer) {
        if (referrer == null || referrer.isBlank()) {
            return null;
        }
        return referrer.length() > MAX_REFERRER_LENGTH
                ? referrer.substring(0, MAX_REFERRER_LENGTH)
                : referrer;
    }
}
