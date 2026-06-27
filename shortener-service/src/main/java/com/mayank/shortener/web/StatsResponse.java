package com.mayank.shortener.web;

import java.time.Instant;
import java.util.List;

/**
 * Stats for a short code.
 *
 * @param clickCount     total recorded clicks
 * @param lastAccessedAt most recent click (UTC), or null if never clicked
 * @param createdAt      when the short URL was created (UTC)
 * @param topReferrers   top referrers by click count (direct clicks excluded)
 */
public record StatsResponse(
        long clickCount,
        Instant lastAccessedAt,
        Instant createdAt,
        List<ReferrerCount> topReferrers) {
}
