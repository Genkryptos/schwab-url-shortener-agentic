package com.mayank.shortener.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * The Url aggregate: a shortened link and its lifecycle metadata.
 *
 * <p>Pure domain type — no framework or persistence annotations. Timestamps are
 * {@link Instant}s and therefore always UTC; the domain never depends on server
 * local time. Persistence mapping lives in
 * {@code com.mayank.shortener.repository.UrlEntity}.
 *
 * <p>Instances are immutable. Use {@link #newUrl} to mint a fresh aggregate and
 * {@link #reconstitute} to rebuild one loaded from storage.
 */
public final class Url {

    private final Long id;
    private final String originalUrl;
    private final String shortCode;
    private final Instant createdAt;
    private final Instant expiresAt;
    private final boolean active;
    private final long clickCount;

    private Url(Long id,
                String originalUrl,
                String shortCode,
                Instant createdAt,
                Instant expiresAt,
                boolean active,
                long clickCount) {
        this.id = id;
        this.originalUrl = Objects.requireNonNull(originalUrl, "originalUrl");
        this.shortCode = Objects.requireNonNull(shortCode, "shortCode");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
        this.expiresAt = expiresAt; // nullable: no expiry
        this.active = active;
        this.clickCount = clickCount;
    }

    /**
     * Mint a new, not-yet-persisted aggregate: no id, active, zero clicks.
     */
    public static Url newUrl(String originalUrl,
                             String shortCode,
                             Instant createdAt,
                             Instant expiresAt) {
        return new Url(null, originalUrl, shortCode, createdAt, expiresAt, true, 0L);
    }

    /**
     * Rebuild an aggregate from persisted state.
     */
    public static Url reconstitute(Long id,
                                   String originalUrl,
                                   String shortCode,
                                   Instant createdAt,
                                   Instant expiresAt,
                                   boolean active,
                                   long clickCount) {
        return new Url(id, originalUrl, shortCode, createdAt, expiresAt, active, clickCount);
    }

    public Optional<Long> id() {
        return Optional.ofNullable(id);
    }

    public String originalUrl() {
        return originalUrl;
    }

    public String shortCode() {
        return shortCode;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Optional<Instant> expiresAt() {
        return Optional.ofNullable(expiresAt);
    }

    public boolean active() {
        return active;
    }

    public long clickCount() {
        return clickCount;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Url other)) {
            return false;
        }
        // Identity by the unique business key; falls back to id when present.
        return Objects.equals(shortCode, other.shortCode)
                && Objects.equals(id, other.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, shortCode);
    }

    @Override
    public String toString() {
        return "Url{id=" + id
                + ", shortCode='" + shortCode + '\''
                + ", active=" + active
                + ", clickCount=" + clickCount + '}';
    }
}
