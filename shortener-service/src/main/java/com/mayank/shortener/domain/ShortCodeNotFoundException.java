package com.mayank.shortener.domain;

/**
 * No URL is mapped to the requested short code. Maps to HTTP 404 — deliberately
 * distinct from {@link ShortCodeGoneException} (410), which means the code once
 * existed but is expired/inactive. Pure domain type — no framework deps.
 */
public class ShortCodeNotFoundException extends RuntimeException {

    private final String code;

    public ShortCodeNotFoundException(String code) {
        super("No URL for short code");
        this.code = code;
    }

    public String code() {
        return code;
    }
}
