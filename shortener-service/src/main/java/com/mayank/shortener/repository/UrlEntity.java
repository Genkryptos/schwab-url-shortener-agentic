package com.mayank.shortener.repository;

import com.mayank.shortener.domain.Url;
import com.mayank.shortener.domain.UrlHashes;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * JPA persistence mapping for the {@link Url} aggregate and the schema mirror
 * Hibernate validates against the Flyway migrations at startup. Lives in the
 * repository layer so the {@link Url} domain type can stay free of JPA.
 *
 * <p>Conversion ({@link #fromDomain}/{@link #toDomain}) and the create factories
 * are plumbing only — no business rules. {@code urlHash} and {@code customAlias}
 * are persistence concerns (idempotency key + namespace flag) and so live here
 * rather than on the domain aggregate.
 */
@Entity
@Table(name = "url")
public class UrlEntity {

    // Id is application-assigned from url_seq before persist, so the short code
    // (Base62 of the id) can be set on the row before it is inserted.
    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private Long id;

    @Column(name = "original_url", nullable = false, length = 2048)
    private String originalUrl;

    @Column(name = "short_code", nullable = false, length = 16)
    private String shortCode;

    @Column(name = "url_hash", nullable = false, length = 64)
    private String urlHash;

    @Column(name = "custom_alias", nullable = false)
    private boolean customAlias;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Column(name = "click_count", nullable = false)
    private long clickCount;

    // SHA-256 hex of the per-URL management token; nullable (legacy rows have none).
    // A persistence/security concern, so it lives here rather than on the domain aggregate.
    @Column(name = "management_token_hash", length = 64)
    private String managementTokenHash;

    protected UrlEntity() {
        // for JPA
    }

    private UrlEntity(Long id,
                      String originalUrl,
                      String shortCode,
                      String urlHash,
                      boolean customAlias,
                      Instant createdAt,
                      Instant expiresAt,
                      boolean active,
                      long clickCount) {
        this.id = id;
        this.originalUrl = originalUrl;
        this.shortCode = shortCode;
        this.urlHash = urlHash;
        this.customAlias = customAlias;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
        this.active = active;
        this.clickCount = clickCount;
    }

    /**
     * New row whose code will be generated from the DB id after persist (alias =
     * false). A null {@code expiresAt} makes it a <em>canonical</em> row eligible
     * for idempotent dedup; a non-null one is a normal, non-deduped row.
     */
    public static UrlEntity forGeneratedCode(String normalizedUrl, String urlHash,
                                             Instant createdAt, Instant expiresAt) {
        return new UrlEntity(null, normalizedUrl, null, urlHash, false, createdAt, expiresAt, true, 0L);
    }

    /** New row using a caller-supplied alias as the short code. */
    public static UrlEntity forAlias(String normalizedUrl, String urlHash, String alias,
                                     Instant createdAt, Instant expiresAt) {
        return new UrlEntity(null, normalizedUrl, alias, urlHash, true, createdAt, expiresAt, true, 0L);
    }

    public static UrlEntity fromDomain(Url url) {
        return new UrlEntity(
                url.id().orElse(null),
                url.originalUrl(),
                url.shortCode(),
                UrlHashes.sha256Hex(url.originalUrl()),
                false,
                url.createdAt(),
                url.expiresAt().orElse(null),
                url.active(),
                url.clickCount());
    }

    public Url toDomain() {
        return Url.reconstitute(id, originalUrl, shortCode, createdAt, expiresAt, active, clickCount);
    }

    /** Assign the application-allocated id before persist. */
    public void assignId(Long id) {
        this.id = id;
    }

    /** Assign the generated short code (Base62 of the id) before persist. */
    public void assignShortCode(String code) {
        this.shortCode = code;
    }

    /** Assign the SHA-256 hash of the per-URL management token before persist. */
    public void assignManagementTokenHash(String hash) {
        this.managementTokenHash = hash;
    }

    public String getManagementTokenHash() {
        return managementTokenHash;
    }

    public Long getId() {
        return id;
    }

    public String getOriginalUrl() {
        return originalUrl;
    }

    public String getShortCode() {
        return shortCode;
    }

    public String getUrlHash() {
        return urlHash;
    }

    public boolean isCustomAlias() {
        return customAlias;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public boolean isActive() {
        return active;
    }

    public long getClickCount() {
        return clickCount;
    }
}
