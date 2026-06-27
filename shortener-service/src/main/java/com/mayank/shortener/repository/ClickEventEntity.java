package com.mayank.shortener.repository;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Append-only click event. One row per recorded redirect; id is database-assigned
 * (identity) since there is no application-derived key here.
 */
@Entity
@Table(name = "click_event")
public class ClickEventEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", nullable = false, updatable = false)
    private Long id;

    @Column(name = "short_code", nullable = false, length = 16)
    private String shortCode;

    @Column(name = "referrer", length = 512)
    private String referrer;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    protected ClickEventEntity() {
        // for JPA
    }

    public ClickEventEntity(String shortCode, String referrer, Instant occurredAt) {
        this.shortCode = shortCode;
        this.referrer = referrer;
        this.occurredAt = occurredAt;
    }

    public Long getId() {
        return id;
    }

    public String getShortCode() {
        return shortCode;
    }

    public String getReferrer() {
        return referrer;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }
}
