package com.mayank.shortener.domain;

/**
 * The supplied URL is malformed, uses an unsupported scheme, or otherwise fails
 * structural validation. Maps to HTTP 400. Pure domain type — no framework deps.
 */
public class InvalidUrlException extends RuntimeException {

    public InvalidUrlException(String message) {
        super(message);
    }
}
