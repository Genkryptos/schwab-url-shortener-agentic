package com.mayank.shortener.repository;

import com.mayank.shortener.domain.Url;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * JPA persistence mapping for the {@link Url} aggregate.
 *
 * <p>This is the schema mirror that Hibernate validates against
 * {@code V1__init.sql} at startup. It deliberately lives in the repository
 * layer so the {@link Url} domain type can stay free of JPA. Conversion happens
 * via {@link #fromDomain(Url)} and {@link #toDomain()} — plumbing only, no
 * business rules.
 */
@Entity
@Table(name = "url")
public class UrlEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "url_id_generator")
    @SequenceGenerator(name = "url_id_generator", sequenceName = "url_seq", allocationSize = 50)
    @Column(name = "id", nullable = false, updatable = false)
    private Long id;

    @Column(name = "original_url", nullable = false, length = 2048)
    private String originalUrl;

    @Column(name = "short_code", nullable = false, length = 16)
    private String shortCode;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Column(name = "click_count", nullable = false)
    private long clickCount;

    protected UrlEntity() {
        // for JPA
    }

    private UrlEntity(Long id,
                      String originalUrl,
                      String shortCode,
                      Instant createdAt,
                      Instant expiresAt,
                      boolean active,
                      long clickCount) {
        this.id = id;
        this.originalUrl = originalUrl;
        this.shortCode = shortCode;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
        this.active = active;
        this.clickCount = clickCount;
    }

    public static UrlEntity fromDomain(Url url) {
        return new UrlEntity(
                url.id().orElse(null),
                url.originalUrl(),
                url.shortCode(),
                url.createdAt(),
                url.expiresAt().orElse(null),
                url.active(),
                url.clickCount());
    }

    public Url toDomain() {
        return Url.reconstitute(id, originalUrl, shortCode, createdAt, expiresAt, active, clickCount);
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
