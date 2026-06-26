package com.mayank.shortener.service;

import java.time.Instant;

/**
 * Input to {@link ShortenService#create}. {@code alias} and {@code expiresAt} are
 * optional (null = absent).
 */
public record CreateShortUrlCommand(String url, String alias, Instant expiresAt) {
}
