package com.mayank.shortener.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Externalized configuration for the shortener.
 *
 * @param baseUrl public base URL used to build the returned short link
 *                (e.g. {@code https://sho.rt}); the code is appended as {@code /code}.
 */
@ConfigurationProperties(prefix = "shortener")
public record ShortenerProperties(String baseUrl) {

    public ShortenerProperties {
        if (baseUrl == null || baseUrl.isBlank()) {
            // Fail fast on misconfiguration rather than emitting broken short links.
            throw new IllegalArgumentException("shortener.base-url must be configured");
        }
        // Normalize away a trailing slash so we don't emit "base//code".
        if (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
    }
}
