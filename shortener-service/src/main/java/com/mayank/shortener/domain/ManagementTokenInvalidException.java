package com.mayank.shortener.domain;

/**
 * A management token was presented but did not match the stored hash (or the row has no token —
 * a legacy, not-manageable row). Mapped to HTTP 403 by the global handler. The message is generic
 * and never reveals the stored value.
 */
public class ManagementTokenInvalidException extends RuntimeException {

    public ManagementTokenInvalidException() {
        super("Invalid management token");
    }
}
