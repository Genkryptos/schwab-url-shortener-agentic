package com.mayank.shortener.web;

import java.time.Instant;

/**
 * The single, stable error contract returned for every failure. No stack traces
 * or framework exception types ever reach the client.
 *
 * @param timestamp when the error was produced (UTC)
 * @param status    HTTP status code
 * @param errorCode stable machine-readable code (e.g. {@code UNSAFE_URL})
 * @param message   human-readable, safe-to-expose description
 * @param path      request path that produced the error
 */
public record ErrorResponse(
        Instant timestamp,
        int status,
        String errorCode,
        String message,
        String path) {
}
