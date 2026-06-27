package com.mayank.shortener.web;

import com.mayank.shortener.analytics.ClickAnalyticsRecorder;
import com.mayank.shortener.config.ShortenerProperties;
import com.mayank.shortener.service.CreateShortUrlCommand;
import com.mayank.shortener.service.CreateShortUrlResult;
import com.mayank.shortener.service.ShortenService;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoints. This layer only translates HTTP ⇄ use cases — no business
 * rules. Errors are produced as typed domain exceptions and mapped centrally by
 * {@link GlobalExceptionHandler}.
 */
@RestController
public class ShortenController {

    private final ShortenService shortenService;
    private final ShortenerProperties properties;
    private final ClickAnalyticsRecorder clickAnalyticsRecorder;

    public ShortenController(ShortenService shortenService,
                            ShortenerProperties properties,
                            ClickAnalyticsRecorder clickAnalyticsRecorder) {
        this.shortenService = shortenService;
        this.properties = properties;
        this.clickAnalyticsRecorder = clickAnalyticsRecorder;
    }

    /** Create (or idempotently return) a short URL. 201 when created, 200 when it already existed. */
    @PostMapping("/api/v1/shorten")
    public ResponseEntity<ShortUrlResponse> shorten(@Valid @RequestBody CreateShortUrlRequest request) {
        CreateShortUrlResult result = shortenService.create(
                new CreateShortUrlCommand(request.url(), request.alias(), request.expiresAt()));
        ShortUrlResponse body = ShortUrlResponse.of(result.url(), properties.baseUrl());
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(body);
    }

    /**
     * Resolve a short code and redirect. 302 to the original URL; unknown → 404,
     * expired/inactive → 410. The path is constrained to the code charset so it
     * doesn't shadow other routes (e.g. {@code /api/...}, {@code /actuator/...}).
     */
    @GetMapping("/{code:[0-9A-Za-z_-]{1,16}}")
    public ResponseEntity<Void> redirect(
            @PathVariable String code,
            @RequestHeader(value = HttpHeaders.REFERER, required = false) String referer) {
        String target = shortenService.resolveTarget(code);
        // Record the click off the critical path — non-blocking, never fails the redirect.
        clickAnalyticsRecorder.record(code, referer);
        // Set Location verbatim — the stored URL is already validated/normalized.
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, target)
                .build();
    }

    /** Soft-delete a short code (active=false) and evict it from the cache. */
    @DeleteMapping("/api/v1/urls/{code:[0-9A-Za-z_-]{1,16}}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String code) {
        shortenService.softDelete(code);
    }
}

