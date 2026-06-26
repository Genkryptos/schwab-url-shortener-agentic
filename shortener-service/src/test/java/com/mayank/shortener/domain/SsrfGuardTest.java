package com.mayank.shortener.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Pure unit tests for the SSRF host denylist — no DNS, fully deterministic. */
class SsrfGuardTest {

    private final SsrfGuard guard = new SsrfGuard();

    @ParameterizedTest
    @ValueSource(strings = {
            "localhost",
            "app.localhost",
            "service.internal",
            "db.local",
            "127.0.0.1",        // loopback /8
            "127.10.20.30",
            "0.0.0.0",          // any-local
            "10.0.0.1",         // RFC1918
            "172.16.5.4",       // RFC1918
            "172.31.255.255",   // RFC1918 edge
            "192.168.1.1",      // RFC1918
            "169.254.169.254",  // link-local / cloud metadata
            "::1",              // IPv6 loopback
            "[::1]",            // bracketed IPv6 loopback
            "fc00::1",          // IPv6 unique-local
            "fd12:3456::1",     // IPv6 unique-local
            "fe80::1",          // IPv6 link-local
    })
    void blocksInternalAndPrivateTargets(String host) {
        assertThat(guard.isBlocked(host)).isTrue();
        assertThatThrownBy(() -> guard.check(host)).isInstanceOf(UnsafeUrlException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "example.com",
            "www.github.com",
            "8.8.8.8",          // public IPv4
            "172.32.0.1",       // just outside 172.16/12
            "11.0.0.1",         // just outside 10/8
            "2606:4700:4700::1111", // public IPv6 (Cloudflare)
    })
    void allowsPublicTargets(String host) {
        assertThat(guard.isBlocked(host)).isFalse();
    }

    @Test
    void blocksNullOrBlankHost() {
        assertThat(guard.isBlocked(null)).isTrue();
        assertThat(guard.isBlocked("  ")).isTrue();
    }
}
