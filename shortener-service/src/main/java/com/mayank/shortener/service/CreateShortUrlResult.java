package com.mayank.shortener.service;

import com.mayank.shortener.domain.Url;

/**
 * Result of {@link ShortenService#create}: the (possibly pre-existing) short URL,
 * whether this call actually created it, and — only on a genuine creation — the
 * plaintext management token (shown once). {@code created == false} means an
 * idempotent hit returned the existing code, with {@code managementToken == null}
 * (only the original creator ever holds the token).
 */
public record CreateShortUrlResult(Url url, boolean created, String managementToken) {
}
