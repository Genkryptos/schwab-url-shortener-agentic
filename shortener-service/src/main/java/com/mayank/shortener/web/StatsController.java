package com.mayank.shortener.web;

import com.mayank.shortener.service.StatsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only stats endpoint. Unknown code → 404 (via the global handler).
 */
@RestController
public class StatsController {

    private final StatsService statsService;

    public StatsController(StatsService statsService) {
        this.statsService = statsService;
    }

    @GetMapping("/api/v1/urls/{code:[0-9A-Za-z_-]{1,16}}/stats")
    public StatsResponse stats(@PathVariable String code) {
        return statsService.stats(code);
    }
}
