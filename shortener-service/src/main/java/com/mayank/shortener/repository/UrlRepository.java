package com.mayank.shortener.repository;

import org.springframework.data.jpa.repository.JpaRepository;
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
}
