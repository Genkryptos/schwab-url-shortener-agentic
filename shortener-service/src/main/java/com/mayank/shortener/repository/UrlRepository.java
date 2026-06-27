package com.mayank.shortener.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/**
 * Persistence port for the Url aggregate, expressed as intent. No business
 * logic lives here — query semantics only.
 */
public interface UrlRepository extends JpaRepository<UrlEntity, Long> {

    /**
     * Look up a short code regardless of active state (e.g. for uniqueness checks).
     */
    Optional<UrlEntity> findByShortCode(String shortCode);

    /**
     * Whether a short code already exists, active or not.
     */
    boolean existsByShortCode(String shortCode);

    /**
     * Resolve a short code among active rows only — the redirect lookup path.
     */
    @Query("select u from UrlEntity u where u.shortCode = :shortCode and u.active = true")
    Optional<UrlEntity> findActiveByShortCode(@Param("shortCode") String shortCode);

    /**
     * The canonical (idempotent) row for a normalized URL: generated code, no
     * expiry. Predicate mirrors the {@code ux_url_canonical} partial unique index.
     */
    @Query("select u from UrlEntity u "
            + "where u.urlHash = :urlHash and u.customAlias = false and u.expiresAt is null")
    Optional<UrlEntity> findCanonicalByUrlHash(@Param("urlHash") String urlHash);

    /**
     * Soft-delete: deactivate the row for a code. @return rows affected (0 if the
     * code does not exist).
     */
    @Modifying
    @Query("update UrlEntity u set u.active = false where u.shortCode = :code")
    int deactivateByShortCode(@Param("code") String code);

    /**
     * Atomically bump the click counter for a code. @return rows affected (0 if
     * the code no longer exists, e.g. deleted between redirect and async write).
     */
    @Modifying
    @Query("update UrlEntity u set u.clickCount = u.clickCount + 1 where u.shortCode = :code")
    int incrementClickCount(@Param("code") String code);
}
