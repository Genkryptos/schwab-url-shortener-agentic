package com.mayank.shortener.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Externalized configuration for the shortener.
 *
 * @param baseUrl      public base URL used to build the returned short link
 *                     (e.g. {@code https://sho.rt}); the code is appended as {@code /code}.
 * @param cache        redirect-cache settings (see {@link Cache})
 * @param analytics    click-analytics settings (see {@link Analytics})
 * @param rateLimit    rate-limit settings for POST /shorten (see {@link RateLimit})
 */
@ConfigurationProperties(prefix = "shortener")
public record ShortenerProperties(String baseUrl,
                                  @DefaultValue Cache cache,
                                  @DefaultValue Analytics analytics,
                                  @DefaultValue RateLimit rateLimit) {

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

    /**
     * Redirect-cache settings. Only the redirect lookup is cached.
     *
     * @param enabled whether to use Redis for the redirect cache (false → no-op,
     *                always serve from the DB)
     * @param ttl     maximum time a mapping is cached; the effective TTL is the
     *                smaller of this and the URL's remaining time-to-expiry
     */
    public record Cache(@DefaultValue("true") boolean enabled,
                        @DefaultValue("1h") Duration ttl) {
    }

    /**
     * Click-analytics settings.
     *
     * @param queueCapacity bounded capacity of the in-app click queue; when full,
     *                      incoming events are dropped (reject policy)
     */
    public record Analytics(@DefaultValue("10000") int queueCapacity) {
    }

    /**
     * Per-client rate-limit settings for {@code POST /shorten}.
     *
     * @param enabled  whether limiting is active
     * @param capacity max requests allowed per {@code period} per client
     * @param period   the refill window (e.g. {@code 1m})
     */
    public record RateLimit(@DefaultValue("true") boolean enabled,
                            @DefaultValue("20") int capacity,
                            @DefaultValue("1m") Duration period) {
    }
}
