package com.mayank.shortener.analytics;

import java.time.Instant;

/**
 * A single recorded redirect. {@code occurredAt} is captured at click time (not
 * at processing time) so analytics stay accurate even when the async write lags.
 *
 * @param shortCode  the code that was resolved
 * @param referrer   the HTTP Referer, normalized/truncated, or null for direct
 * @param occurredAt when the redirect happened (UTC)
 */
public record ClickEvent(String shortCode, String referrer, Instant occurredAt) {
}
