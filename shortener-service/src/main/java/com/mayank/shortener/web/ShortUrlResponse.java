package com.mayank.shortener.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mayank.shortener.domain.Url;
import java.time.Instant;

/**
 * Response body for a created/resolved short URL.
 *
 * @param shortCode       the code (generated or alias)
 * @param shortUrl        full short link ({@code baseUrl + "/" + shortCode})
 * @param originalUrl     the normalized target URL
 * @param createdAt       creation instant (UTC)
 * @param expiresAt       expiry instant (UTC), or null if it never expires
 * @param managementToken the per-URL management token — returned ONCE on a genuine create
 *                        (201); save it, it is shown only this once and required to delete the URL
 *                        or view its stats. Omitted (null) on an idempotent hit (200).
 */
public record ShortUrlResponse(
        String shortCode,
        String shortUrl,
        String originalUrl,
        Instant createdAt,
        Instant expiresAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) String managementToken) {

    public static ShortUrlResponse of(Url url, String baseUrl, String managementToken) {
        return new ShortUrlResponse(
                url.shortCode(),
                baseUrl + "/" + url.shortCode(),
                url.originalUrl(),
                url.createdAt(),
                url.expiresAt().orElse(null),
                managementToken);
    }
}
