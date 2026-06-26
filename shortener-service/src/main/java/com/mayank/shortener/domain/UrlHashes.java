package com.mayank.shortener.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Deterministic SHA-256 hex of a (normalized) URL. Pure, no framework deps.
 *
 * <p>Used as the idempotency key for canonical creates: the unique constraint and
 * dedup lookup work over this fixed-width 64-char digest rather than the URL
 * itself, which avoids btree index-size limits on long URLs while still meaning
 * "exact normalized-URL match".
 */
public final class UrlHashes {

    private UrlHashes() {
    }

    /** @return lowercase 64-char SHA-256 hex of {@code value}. */
    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the JLS; absence is an unrecoverable environment fault.
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
