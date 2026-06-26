package com.mayank.shortener.service;

import com.mayank.shortener.domain.Url;

/**
 * Result of {@link ShortenService#create}: the (possibly pre-existing) short URL,
 * and whether this call actually created it. {@code created == false} means an
 * idempotent hit returned the existing code.
 */
public record CreateShortUrlResult(Url url, boolean created) {
}
