package com.mayank.shortener.service;

import com.mayank.shortener.domain.ShortCodeNotFoundException;
import com.mayank.shortener.repository.ClickEventRepository;
import com.mayank.shortener.repository.UrlEntity;
import com.mayank.shortener.repository.UrlRepository;
import com.mayank.shortener.web.ReferrerCount;
import com.mayank.shortener.web.StatsResponse;
import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-side for click analytics. Aggregates the running counter (on {@code url})
 * with the event log for last-accessed time and top referrers.
 */
@Service
public class StatsService {

    private static final int TOP_REFERRERS = 10;

    private final UrlRepository urlRepository;
    private final ClickEventRepository clickEventRepository;

    public StatsService(UrlRepository urlRepository, ClickEventRepository clickEventRepository) {
        this.urlRepository = urlRepository;
        this.clickEventRepository = clickEventRepository;
    }

    @Transactional(readOnly = true)
    public StatsResponse stats(String code, String managementToken) {
        UrlEntity url = urlRepository.findByShortCode(code)
                .orElseThrow(() -> new ShortCodeNotFoundException(code));
        // Stats are gated by the same per-URL capability token as delete.
        ShortenService.requireManagementToken(url, managementToken);

        Instant lastAccessedAt = clickEventRepository.findLastAccessedAt(code).orElse(null);

        List<ReferrerCount> topReferrers = clickEventRepository
                .findTopReferrers(code, PageRequest.of(0, TOP_REFERRERS))
                .stream()
                .map(p -> new ReferrerCount(p.getReferrer(), p.getCount()))
                .toList();

        return new StatsResponse(url.getClickCount(), lastAccessedAt, url.getCreatedAt(), topReferrers);
    }
}
