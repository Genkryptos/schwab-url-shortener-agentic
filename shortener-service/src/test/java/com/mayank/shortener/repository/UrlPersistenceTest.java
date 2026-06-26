package com.mayank.shortener.repository;

import com.mayank.shortener.domain.Url;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Persistence behaviour for the Url aggregate against a real PostgreSQL.
 * Booting the full context here also proves V1__init.sql applies on a fresh DB
 * and that Hibernate {@code validate} accepts the entity-vs-schema mapping.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        // Persistence-only slice: keep Redis out of this test's context.
        properties = "spring.autoconfigure.exclude="
                + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisReactiveAutoConfiguration")
@Testcontainers
class UrlPersistenceTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    private UrlRepository repository;

    @Autowired
    private UrlWriter writer; // ids are allocated here (app-assigned), so insert via the real path

    @AfterEach
    void cleanUp() {
        repository.deleteAll();
    }

    @Test
    void persistsAndReadsBackEveryFieldInUtc() {
        Instant createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant expiresAt = createdAt.plus(7, ChronoUnit.DAYS);
        Url url = Url.newUrl("https://example.com/a/very/long/path?with=query", "abc123", createdAt, expiresAt);

        UrlEntity saved = writer.insert(UrlEntity.fromDomain(url));
        assertThat(saved.getId()).isNotNull();

        Url readBack = repository.findById(saved.getId()).orElseThrow().toDomain();
        assertThat(readBack.id()).contains(saved.getId());
        assertThat(readBack.originalUrl()).isEqualTo("https://example.com/a/very/long/path?with=query");
        assertThat(readBack.shortCode()).isEqualTo("abc123");
        assertThat(readBack.createdAt()).isEqualTo(createdAt);
        assertThat(readBack.expiresAt()).contains(expiresAt);
        assertThat(readBack.active()).isTrue();
        assertThat(readBack.clickCount()).isZero();
    }

    @Test
    void allowsNullExpiry() {
        Instant createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Url url = Url.newUrl("https://example.com/no-expiry", "noexp1", createdAt, null);

        UrlEntity saved = writer.insert(UrlEntity.fromDomain(url));

        Url readBack = repository.findById(saved.getId()).orElseThrow().toDomain();
        assertThat(readBack.expiresAt()).isEmpty();
    }

    @Test
    void findActiveByShortCodeIgnoresInactiveRows() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Url inactive = Url.reconstitute(null, "https://example.com/gone", "gone01", now, null, false, 0L);
        writer.insert(UrlEntity.fromDomain(inactive));

        assertThat(repository.findByShortCode("gone01")).isPresent();
        assertThat(repository.findActiveByShortCode("gone01")).isEmpty();

        Url active = Url.newUrl("https://example.com/live", "live01", now, null);
        writer.insert(UrlEntity.fromDomain(active));
        assertThat(repository.findActiveByShortCode("live01")).isPresent();
    }

    @Test
    void enforcesShortCodeUniquenessAtTheDatabase() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        writer.insert(UrlEntity.fromDomain(Url.newUrl("https://first.example", "dupkey", now, null)));

        assertThatThrownBy(() ->
                writer.insert(UrlEntity.fromDomain(Url.newUrl("https://second.example", "dupkey", now, null))))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
