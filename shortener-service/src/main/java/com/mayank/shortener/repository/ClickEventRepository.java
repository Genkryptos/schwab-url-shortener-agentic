package com.mayank.shortener.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Read/write access to the click-event log. Writes are appends (inherited
 * {@code save}); reads are aggregates for the stats endpoint. No business logic.
 */
public interface ClickEventRepository extends JpaRepository<ClickEventEntity, Long> {

    /** Most recent access time for a code, or empty if it has never been clicked. */
    @Query("select max(c.occurredAt) from ClickEventEntity c where c.shortCode = :code")
    Optional<Instant> findLastAccessedAt(@Param("code") String code);

    /** Top referrers for a code by click count (direct/no-referrer clicks excluded). */
    @Query("select c.referrer as referrer, count(c) as count from ClickEventEntity c "
            + "where c.shortCode = :code and c.referrer is not null "
            + "group by c.referrer order by count(c) desc")
    List<ReferrerCountProjection> findTopReferrers(@Param("code") String code, Pageable pageable);

    /** Remove all events for a code (delete use case; no FK cascade — see V3). */
    long deleteByShortCode(String shortCode);
}
