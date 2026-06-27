package com.mayank.shortener.analytics;

/**
 * Consumes click events drained from the in-app queue and records them durably.
 *
 * <p><b>This is the Kafka seam.</b> Today the only implementation
 * ({@link DbClickEventSink}) writes straight to Postgres, which is correct for a
 * single instance. At multi-instance scale — where in-app buffering would lose
 * events per node on crash and counters would contend across instances — this is
 * the exact point to introduce a durable log: the sink becomes a Kafka producer,
 * and a separate consumer owns the aggregation. The producer (the redirect path
 * and {@link ClickAnalyticsRecorder}) is unaffected. The interface exists for
 * that anticipated swap.
 */
public interface ClickEventSink {

    void accept(ClickEvent event);
}
