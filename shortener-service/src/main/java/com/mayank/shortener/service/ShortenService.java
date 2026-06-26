package com.mayank.shortener.service;

import com.mayank.shortener.domain.AliasAlreadyExistsException;
import com.mayank.shortener.domain.Aliases;
import com.mayank.shortener.domain.InvalidUrlException;
import com.mayank.shortener.domain.ShortCodeGoneException;
import com.mayank.shortener.domain.ShortCodeNotFoundException;
import com.mayank.shortener.domain.Url;
import com.mayank.shortener.domain.UrlHashes;
import com.mayank.shortener.domain.UrlValidator;
import com.mayank.shortener.repository.UrlEntity;
import com.mayank.shortener.repository.UrlRepository;
import com.mayank.shortener.repository.UrlWriter;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

/**
 * Use cases for shortening and resolving URLs.
 *
 * <h2>Create — concurrency &amp; failure semantics</h2>
 * <ul>
 *   <li><b>Canonical</b> (no alias, no expiry): idempotent. We look up the
 *       existing row by URL hash and return it; otherwise we insert. Two
 *       concurrent identical creates can both miss the read, but the
 *       {@code ux_url_canonical} unique index admits only one — the loser catches
 *       the integrity violation and re-reads the winner's row. Net effect: exactly
 *       one row, same code returned to both. No duplicate, no retry storm.</li>
 *   <li><b>Custom alias</b>: bypasses generation. Uniqueness is enforced by the
 *       {@code short_code} unique index; a clash becomes a typed
 *       {@link AliasAlreadyExistsException} (HTTP 409).</li>
 *   <li><b>Generated + expiry</b>: a normal, non-deduped row (excluded from the
 *       canonical index by its non-null expiry).</li>
 *   <li><b>Partial failure</b>: Postgres is the system of record; if it is
 *       unavailable, create fails (mapped to 500). There is no optional
 *       dependency on this path to degrade around.</li>
 * </ul>
 *
 * <h2>Resolve</h2>
 * Read-only and naturally idempotent/safe under concurrency. Unknown code → 404;
 * expired or deactivated → 410. (Click accounting is deferred to the async
 * analytics phase so the redirect path stays read-only here.)
 */
@Service
public class ShortenService {

    private final UrlRepository repository;
    private final UrlWriter writer;
    private final UrlValidator urlValidator;
    private final Clock clock;

    public ShortenService(UrlRepository repository,
                          UrlWriter writer,
                          UrlValidator urlValidator,
                          Clock clock) {
        this.repository = repository;
        this.writer = writer;
        this.urlValidator = urlValidator;
        this.clock = clock;
    }

    public CreateShortUrlResult create(CreateShortUrlCommand command) {
        UrlValidator.ValidatedUrl validated = urlValidator.validate(command.url());
        String normalized = validated.normalized();
        String urlHash = UrlHashes.sha256Hex(normalized);
        Instant now = clock.instant();

        Instant expiresAt = command.expiresAt();
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            throw new InvalidUrlException("expiresAt must be in the future");
        }

        if (hasAlias(command)) {
            return createWithAlias(command.alias(), normalized, urlHash, now, expiresAt);
        }
        if (expiresAt != null) {
            // Generated code but non-canonical (has expiry) — not deduplicated.
            UrlEntity saved = writer.insert(UrlEntity.forGeneratedCode(normalized, urlHash, now, expiresAt));
            return new CreateShortUrlResult(saved.toDomain(), true);
        }
        return createCanonical(normalized, urlHash, now);
    }

    @Transactional(readOnly = true)
    public Url resolve(String code) {
        Url url = repository.findByShortCode(code)
                .map(UrlEntity::toDomain)
                .orElseThrow(() -> new ShortCodeNotFoundException(code));
        if (!url.active()) {
            throw new ShortCodeGoneException(code);
        }
        boolean expired = url.expiresAt()
                .map(expiry -> !expiry.isAfter(clock.instant()))
                .orElse(false);
        if (expired) {
            throw new ShortCodeGoneException(code);
        }
        return url;
    }

    private CreateShortUrlResult createWithAlias(String alias, String normalized, String urlHash,
                                                 Instant now, Instant expiresAt) {
        Aliases.validate(alias);
        try {
            UrlEntity saved = writer.insert(UrlEntity.forAlias(normalized, urlHash, alias, now, expiresAt));
            return new CreateShortUrlResult(saved.toDomain(), true);
        } catch (DataIntegrityViolationException conflict) {
            throw new AliasAlreadyExistsException(alias, conflict);
        }
    }

    private CreateShortUrlResult createCanonical(String normalized, String urlHash, Instant now) {
        Optional<UrlEntity> existing = repository.findCanonicalByUrlHash(urlHash);
        if (existing.isPresent()) {
            return new CreateShortUrlResult(existing.get().toDomain(), false);
        }
        try {
            UrlEntity saved = writer.insert(UrlEntity.forGeneratedCode(normalized, urlHash, now, null));
            return new CreateShortUrlResult(saved.toDomain(), true);
        } catch (DataIntegrityViolationException race) {
            // Lost a concurrent create for the same URL — the winner's row now exists.
            return repository.findCanonicalByUrlHash(urlHash)
                    .map(entity -> new CreateShortUrlResult(entity.toDomain(), false))
                    .orElseThrow(() -> race);
        }
    }

    private static boolean hasAlias(CreateShortUrlCommand command) {
        return command.alias() != null && !command.alias().isBlank();
    }
}
