package com.mayank.shortener.domain;

/**
 * The short code exists but is no longer usable — expired or deactivated. Maps to
 * HTTP 410 Gone, deliberately distinct from {@link ShortCodeNotFoundException}
 * (404): the resource was valid and is now permanently unavailable, which is
 * useful signal for clients and crawlers. Pure domain type — no framework deps.
 */
public class ShortCodeGoneException extends RuntimeException {

    private final String code;

    public ShortCodeGoneException(String code) {
        super("Short code is no longer available");
        this.code = code;
    }

    public String code() {
        return code;
    }
}
