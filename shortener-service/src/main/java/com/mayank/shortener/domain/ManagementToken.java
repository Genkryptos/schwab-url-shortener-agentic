package com.mayank.shortener.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Per-URL management capability token. A high-entropy secret is returned <em>once</em> at create
 * time; only its SHA-256 hash is ever persisted. Presenting the plaintext later proves the holder
 * may manage (soft-delete / view stats for) that specific URL — a per-resource capability, not an
 * identity. No user accounts, no Spring Security: deliberately lightweight for a prototype.
 *
 * <p>Pure domain type — no framework deps. Token plaintext is never stored and never logged.
 */
public final class ManagementToken {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int TOKEN_BYTES = 32; // 256-bit

    private ManagementToken() {
    }

    /** A fresh 256-bit token, base64url without padding. Plaintext — show once, never store/log. */
    public static String generate() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** SHA-256 hex of a token — the only form ever persisted. */
    public static String hash(String token) {
        return UrlHashes.sha256Hex(token);
    }

    /**
     * Constant-time check that {@code presented} hashes to {@code storedHash}. Returns {@code false}
     * for a null/blank presented token or a null/blank stored hash — so legacy rows without a token
     * hash are treated as not-manageable.
     */
    public static boolean matches(String presented, String storedHash) {
        if (presented == null || presented.isBlank()
                || storedHash == null || storedHash.isBlank()) {
            return false;
        }
        byte[] presentedHash = hash(presented).getBytes(StandardCharsets.UTF_8);
        byte[] stored = storedHash.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(presentedHash, stored); // constant-time
    }
}
