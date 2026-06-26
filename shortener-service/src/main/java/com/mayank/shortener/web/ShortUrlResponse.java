package com.mayank.shortener.web;

import com.mayank.shortener.domain.Url;

import java.time.Instant;

/**
 * Response body for a created/resolved short URL.
 *
 * @param shortCode   the code (generated or alias)
 * @param shortUrl    full short link ({@code baseUrl + "/" + shortCode})
 * @param originalUrl the normalized target URL
 * @param createdAt   creation instant (UTC)
 * @param expiresAt   expiry instant (UTC), or null if it never expires
 */
public record ShortUrlResponse(
        String shortCode,
        String shortUrl,
        String originalUrl,
        Instant createdAt,
        Instant expiresAt) {

    public static ShortUrlResponse of(Url url, String baseUrl) {
        return new ShortUrlResponse(
                url.shortCode(),
                baseUrl + "/" + url.shortCode(),
                url.originalUrl(),
                url.createdAt(),
                url.expiresAt().orElse(null));
    }
}
