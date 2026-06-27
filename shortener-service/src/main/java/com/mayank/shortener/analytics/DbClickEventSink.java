package com.mayank.shortener.analytics;

import com.mayank.shortener.repository.ClickEventEntity;
import com.mayank.shortener.repository.ClickEventRepository;
import com.mayank.shortener.repository.UrlRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Default {@link ClickEventSink}: bumps the running counter on {@code url} and
 * appends the event row, atomically. Runs on the single analytics worker thread,
 * so counter updates serialize without lock contention.
 */
@Component
public class DbClickEventSink implements ClickEventSink {

    private final UrlRepository urlRepository;
    private final ClickEventRepository clickEventRepository;

    public DbClickEventSink(UrlRepository urlRepository, ClickEventRepository clickEventRepository) {
        this.urlRepository = urlRepository;
        this.clickEventRepository = clickEventRepository;
    }

    @Override
    @Transactional
    public void accept(ClickEvent event) {
        int updated = urlRepository.incrementClickCount(event.shortCode());
        if (updated == 0) {
            return; // code was deleted between redirect and write; don't log an orphan
        }
        clickEventRepository.save(
                new ClickEventEntity(event.shortCode(), event.referrer(), event.occurredAt()));
    }
}
