package com.mayank.shortener.domain;

/**
 * The supplied URL targets a host that is disallowed for SSRF reasons (loopback,
 * link-local/metadata, private RFC1918 ranges, {@code *.internal}, …). Maps to
 * HTTP 400. The blocked host is retained for server-side logging but should not
 * be echoed verbatim to clients. Pure domain type — no framework deps.
 */
public class UnsafeUrlException extends RuntimeException {

    private final String host;

    public UnsafeUrlException(String host) {
        super("URL targets a disallowed host");
        this.host = host;
    }

    /** The rejected host (for logging, not for client responses). */
    public String host() {
        return host;
    }
}
