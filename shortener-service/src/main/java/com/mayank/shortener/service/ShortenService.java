package com.mayank.shortener.service;

import com.mayank.shortener.cache.RedirectCache;
import com.mayank.shortener.config.ShortenerProperties;
import com.mayank.shortener.domain.AliasAlreadyExistsException;
import com.mayank.shortener.domain.Aliases;
import com.mayank.shortener.domain.InvalidUrlException;
import com.mayank.shortener.domain.ManagementToken;
import com.mayank.shortener.domain.ManagementTokenInvalidException;
import com.mayank.shortener.domain.ManagementTokenRequiredException;
import com.mayank.shortener.domain.ShortCodeGoneException;
import com.mayank.shortener.domain.ShortCodeNotFoundException;
import com.mayank.shortener.domain.Url;
import com.mayank.shortener.domain.UrlHashes;
import com.mayank.shortener.domain.UrlValidator;
import com.mayank.shortener.repository.UrlEntity;
import com.mayank.shortener.repository.UrlRepository;
import com.mayank.shortener.repository.UrlWriter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
    private final UrlWriter writer;
    private final UrlValidator urlValidator;
    private final RedirectCache redirectCache;
    private final Duration maxCacheTtl;
    private final Clock clock;

    private final MeterRegistry meterRegistry;
    private final Timer redirectTimer;
    private final Counter cacheHits;
    private final Counter cacheMisses;

    public ShortenService(UrlRepository repository,
                          UrlWriter writer,
                          UrlValidator urlValidator,
                          RedirectCache redirectCache,
                          ShortenerProperties properties,
                          Clock clock,
                          MeterRegistry meterRegistry) {
        this.repository = repository;
        this.writer = writer;
        this.urlValidator = urlValidator;
        this.redirectCache = redirectCache;
        this.maxCacheTtl = properties.cache().ttl();
        this.clock = clock;
        this.meterRegistry = meterRegistry;
        this.redirectTimer = Timer.builder("shortener.redirect.latency")
                .description("Latency of resolving a short code for redirect")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(meterRegistry);
        this.cacheHits = meterRegistry.counter("shortener.cache.redirect", "result", "hit");
        this.cacheMisses = meterRegistry.counter("shortener.cache.redirect", "result", "miss");
    }

    public CreateShortUrlResult create(CreateShortUrlCommand command) {
        CreateShortUrlResult result = doCreate(command); // throws before counting on validation/SSRF
        // Note: avoid a ".created" suffix — Prometheus reserves "_created" for counters.
        meterRegistry.counter("shortener.shorten.requests", "outcome",
                result.created() ? "created" : "existing").increment();
        return result;
    }

    private CreateShortUrlResult doCreate(CreateShortUrlCommand command) {
        UrlValidator.ValidatedUrl validated = urlValidator.validate(command.url());
        String normalized = validated.normalized();
        String urlHash = UrlHashes.sha256Hex(normalized);
        Instant now = clock.instant();

        Instant expiresAt = command.expiresAt();
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            throw new InvalidUrlException("expiresAt must be in the future");
        }

        // Per-URL management token: plaintext returned once to the creator, only its hash stored.
        String token = ManagementToken.generate();
        String tokenHash = ManagementToken.hash(token);

        if (hasAlias(command)) {
            return createWithAlias(command.alias(), normalized, urlHash, now, expiresAt, token, tokenHash);
        }
        if (expiresAt != null) {
            // Generated code but non-canonical (has expiry) — not deduplicated.
            UrlEntity entity = UrlEntity.forGeneratedCode(normalized, urlHash, now, expiresAt);
            entity.assignManagementTokenHash(tokenHash);
            UrlEntity saved = writer.insert(entity);
            return new CreateShortUrlResult(saved.toDomain(), true, token);
        }
        return createCanonical(normalized, urlHash, now, token, tokenHash);
    }

    /**
     * Resolve a short code to its target URL for redirecting (cache-aside).
     *
     * @throws ShortCodeNotFoundException if the code is unknown (→ 404)
     * @throws ShortCodeGoneException     if it is expired or deactivated (→ 410)
     */
    public String resolveTarget(String code) {
        return redirectTimer.record(() -> doResolveTarget(code));
    }

    private String doResolveTarget(String code) {
        Optional<String> cached = redirectCache.lookup(code);
        if (cached.isPresent()) {
            cacheHits.increment();
            return cached.get();
        }
        cacheMisses.increment();
        Url url = loadValid(code); // DB read; throws 404/410
        Instant now = clock.instant();
        redirectCache.store(code, url.originalUrl(), cacheTtl(url, now));
        return url.originalUrl();
    }

    /**
     * Soft-delete a short code: mark it inactive and evict it from the cache. The
     * row and its click history are retained; the code thereafter resolves to 410
     * Gone. Unknown code → 404.
     *
     * <p>Eviction is best-effort: if Redis is unavailable the stale mapping
     * persists at most until its (expiry-bounded) TTL — we favor availability over
     * immediate global eviction, consistent with never failing on a cache outage.
     */
    @Transactional
    public void softDelete(String code, String managementToken) {
        UrlEntity entity = repository.findByShortCode(code)
                .orElseThrow(() -> new ShortCodeNotFoundException(code));
        requireManagementToken(entity, managementToken);
        repository.deactivateByShortCode(code);
        redirectCache.evict(code);
    }

    /**
     * Authorize a management operation on {@code entity} by the presented capability token.
     * Missing token → {@link ManagementTokenRequiredException} (401); wrong token, or a legacy row
     * with no stored hash → {@link ManagementTokenInvalidException} (403). Constant-time compare.
     */
    static void requireManagementToken(UrlEntity entity, String token) {
        if (token == null || token.isBlank()) {
            throw new ManagementTokenRequiredException();
        }
        if (!ManagementToken.matches(token, entity.getManagementTokenHash())) {
            throw new ManagementTokenInvalidException();
        }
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
                                                 Instant now, Instant expiresAt,
                                                 String token, String tokenHash) {
        Aliases.validate(alias);
        try {
            UrlEntity entity = UrlEntity.forAlias(normalized, urlHash, alias, now, expiresAt);
            entity.assignManagementTokenHash(tokenHash);
            UrlEntity saved = writer.insert(entity);
            return new CreateShortUrlResult(saved.toDomain(), true, token);
        } catch (DataIntegrityViolationException conflict) {
            throw new AliasAlreadyExistsException(alias, conflict);
        }
    }

    private CreateShortUrlResult createCanonical(String normalized, String urlHash, Instant now,
                                                 String token, String tokenHash) {
        Optional<UrlEntity> existing = repository.findCanonicalByUrlHash(urlHash);
        if (existing.isPresent()) {
            // Idempotent hit returns the existing row — never a token (only the original creator has it).
            return new CreateShortUrlResult(existing.get().toDomain(), false, null);
        }
        try {
            UrlEntity entity = UrlEntity.forGeneratedCode(normalized, urlHash, now, null);
            entity.assignManagementTokenHash(tokenHash);
            UrlEntity saved = writer.insert(entity);
            return new CreateShortUrlResult(saved.toDomain(), true, token);
        } catch (DataIntegrityViolationException race) {
            // Lost a concurrent create for the same URL — the winner's row now exists.
            return repository.findCanonicalByUrlHash(urlHash)
                    .map(entity -> new CreateShortUrlResult(entity.toDomain(), false, null))
                    .orElseThrow(() -> race);
        }
    }

    private static boolean hasAlias(CreateShortUrlCommand command) {
        return command.alias() != null && !command.alias().isBlank();
    }
}
