package com.mayank.shortener.service;

import com.mayank.shortener.cache.RedirectCache;
import com.mayank.shortener.config.ShortenerProperties;
import com.mayank.shortener.domain.AliasAlreadyExistsException;
import com.mayank.shortener.domain.Aliases;
import com.mayank.shortener.domain.InvalidUrlException;
import com.mayank.shortener.domain.ShortCodeGoneException;
import com.mayank.shortener.domain.ShortCodeNotFoundException;
import com.mayank.shortener.domain.Url;
import com.mayank.shortener.domain.UrlHashes;
import com.mayank.shortener.domain.UrlValidator;
import com.mayank.shortener.repository.ClickEventRepository;
import com.mayank.shortener.repository.UrlEntity;
import com.mayank.shortener.repository.UrlRepository;
import com.mayank.shortener.repository.UrlWriter;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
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
 * <h2>Resolve (cache-aside)</h2>
 * Read-only, idempotent, safe under concurrency. Look the code up in the redirect
 * cache; on a miss go to the DB and populate. Unknown code → 404; expired or
 * deactivated → 410. (Click accounting is deferred to the async analytics phase so
 * the redirect path stays read-only here.)
 *
 * <p><b>Correctness is invariant to cache state.</b> We populate the cache only
 * after the DB confirms the mapping is active and not expired, and we bound the
 * TTL to the URL's remaining time-to-expiry — so a cache hit can never serve an
 * expired or unknown URL. {@link #delete} evicts. If Redis is unavailable, the
 * cache degrades to a no-op (see {@link RedirectCache}) and we serve from the DB;
 * a redirect never 5xx's because of a cache outage.
 *
 * <p>Only the redirect lookup is cached — never the create path.
 */
@Service
public class ShortenService {

    private final UrlRepository repository;
    private final ClickEventRepository clickEventRepository;
    private final UrlWriter writer;
    private final UrlValidator urlValidator;
    private final RedirectCache redirectCache;
    private final Duration maxCacheTtl;
    private final Clock clock;

    public ShortenService(UrlRepository repository,
                          ClickEventRepository clickEventRepository,
                          UrlWriter writer,
                          UrlValidator urlValidator,
                          RedirectCache redirectCache,
                          ShortenerProperties properties,
                          Clock clock) {
        this.repository = repository;
        this.clickEventRepository = clickEventRepository;
        this.writer = writer;
        this.urlValidator = urlValidator;
        this.redirectCache = redirectCache;
        this.maxCacheTtl = properties.cache().ttl();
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

    /**
     * Resolve a short code to its target URL for redirecting (cache-aside).
     *
     * @throws ShortCodeNotFoundException if the code is unknown (→ 404)
     * @throws ShortCodeGoneException     if it is expired or deactivated (→ 410)
     */
    public String resolveTarget(String code) {
        Optional<String> cached = redirectCache.lookup(code);
        if (cached.isPresent()) {
            return cached.get();
        }
        Url url = loadValid(code); // DB read; throws 404/410
        Instant now = clock.instant();
        redirectCache.store(code, url.originalUrl(), cacheTtl(url, now));
        return url.originalUrl();
    }

    /**
     * Delete the URL for a short code and evict it from the cache. Eviction is
     * best-effort: if Redis is unavailable the stale mapping persists at most until
     * its (expiry-bounded) TTL — we favor availability over immediate global
     * eviction, consistent with never failing a request on a cache outage.
     */
    @Transactional
    public void delete(String code) {
        clickEventRepository.deleteByShortCode(code); // no FK cascade — clean up explicitly
        repository.deleteByShortCode(code);
        redirectCache.evict(code);
    }

    /** DB lookup with active/expiry checks. */
    private Url loadValid(String code) {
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

    /** Bounded TTL: the smaller of the configured max and the remaining time-to-expiry. */
    private Duration cacheTtl(Url url, Instant now) {
        return url.expiresAt()
                .map(expiry -> {
                    Duration untilExpiry = Duration.between(now, expiry);
                    return untilExpiry.compareTo(maxCacheTtl) < 0 ? untilExpiry : maxCacheTtl;
                })
                .orElse(maxCacheTtl);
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
