package com.mayank.shortener.web;

import jakarta.validation.constraints.NotBlank;

import java.time.Instant;

/**
 * Request body for {@code POST /api/v1/shorten}.
 *
 * <p>Only presence is validated here ({@code url} required); scheme/SSRF and
 * alias rules are enforced as typed domain checks in the service so they produce
 * the same stable error contract.
 *
 * @param url       the URL to shorten (required)
 * @param alias     optional custom alias (bypasses code generation)
 * @param expiresAt optional UTC expiry instant
 */
public record CreateShortUrlRequest(
        @NotBlank String url,
        String alias,
        Instant expiresAt) {
}
