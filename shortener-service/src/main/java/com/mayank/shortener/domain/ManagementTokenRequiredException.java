package com.mayank.shortener.domain;

/**
 * No management token was presented for an operation that requires one (soft-delete, stats).
 * Mapped to HTTP 401 by the global handler.
 */
public class ManagementTokenRequiredException extends RuntimeException {

    public ManagementTokenRequiredException() {
        super("A management token is required for this operation");
    }
}
