package com.mayank.shortener.web;

import com.mayank.shortener.service.StatsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only stats endpoint. Unknown code → 404 (via the global handler).
 */
@RestController
@Tag(name = "Stats", description = "Click analytics for a short code")
public class StatsController {

    private static final String STATS_EXAMPLE = """
            {"clickCount":42,
             "lastAccessedAt":"2026-06-27T10:14:59Z",
             "createdAt":"2026-06-20T08:00:00Z",
             "topReferrers":[{"referrer":"https://news.example/article","count":30},
                             {"referrer":"https://t.co/abc","count":12}]}""";
    private static final String NOT_FOUND_EXAMPLE = """
            {"timestamp":"2026-06-27T10:15:30Z","status":404,"errorCode":"NOT_FOUND",
             "message":"No URL for short code","path":"/api/v1/urls/missing/stats"}""";

    private final StatsService statsService;

    public StatsController(StatsService statsService) {
        this.statsService = statsService;
    }

    @Operation(summary = "Get click stats for a short code",
            description = "Requires the per-URL management token (X-Management-Token header) "
                    + "returned when the URL was created.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Stats",
                    content = @Content(schema = @Schema(implementation = StatsResponse.class),
                            examples = @ExampleObject(value = STATS_EXAMPLE))),
            @ApiResponse(responseCode = "401", description = "Management token missing",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "403", description = "Management token invalid",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Unknown code",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class),
                            examples = @ExampleObject(value = NOT_FOUND_EXAMPLE)))})
    @GetMapping("/api/v1/urls/{code:[0-9A-Za-z_-]{1,16}}/stats")
    public StatsResponse stats(
            @PathVariable String code,
            @RequestHeader(value = ShortenController.MANAGEMENT_TOKEN_HEADER, required = false)
            String managementToken) {
        return statsService.stats(code, managementToken);
    }
}
