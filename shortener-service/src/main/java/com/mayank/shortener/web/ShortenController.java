package com.mayank.shortener.web;

import com.mayank.shortener.analytics.ClickAnalyticsRecorder;
import com.mayank.shortener.config.ShortenerProperties;
import com.mayank.shortener.service.CreateShortUrlCommand;
import com.mayank.shortener.service.CreateShortUrlResult;
import com.mayank.shortener.service.ShortenService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoints. This layer only translates HTTP ⇄ use cases — no business
 * rules. Errors are produced as typed domain exceptions and mapped centrally by
 * {@link GlobalExceptionHandler} to the shared {@link ErrorResponse} contract.
 */
@RestController
@Tag(name = "URLs", description = "Create, resolve, and delete short URLs")
public class ShortenController {

    private static final String CREATE_REQUEST_EXAMPLE = """
            {"url": "https://example.com/some/very/long/path?ref=newsletter"}""";
    /** Header carrying the per-URL management token on delete/stats. */
    public static final String MANAGEMENT_TOKEN_HEADER = "X-Management-Token";

    private static final String CREATE_RESPONSE_EXAMPLE = """
            {"shortCode":"3k",
             "shortUrl":"http://localhost:8080/3k",
             "originalUrl":"https://example.com/some/very/long/path?ref=newsletter",
             "createdAt":"2026-06-27T10:15:30Z",
             "expiresAt":null,
             "managementToken":"save-this-shown-once-<base64url>"}""";
    private static final String UNSAFE_URL_EXAMPLE = """
            {"timestamp":"2026-06-27T10:15:30Z","status":400,"errorCode":"UNSAFE_URL",
             "message":"URL targets a disallowed host","path":"/api/v1/shorten"}""";
    private static final String RATE_LIMITED_EXAMPLE = """
            {"timestamp":"2026-06-27T10:15:30Z","status":429,"errorCode":"RATE_LIMITED",
             "message":"Too many requests","path":"/api/v1/shorten"}""";
    private static final String GONE_EXAMPLE = """
            {"timestamp":"2026-06-27T10:15:30Z","status":410,"errorCode":"GONE",
             "message":"Short code is no longer available","path":"/abc123"}""";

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

    @Operation(summary = "Create (or idempotently return) a short URL",
            description = "201 when newly created, 200 when an identical URL already had a code. "
                    + "Rate-limited per client IP.")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Created",
                    content = @Content(schema = @Schema(implementation = ShortUrlResponse.class),
                            examples = @ExampleObject(value = CREATE_RESPONSE_EXAMPLE))),
            @ApiResponse(responseCode = "200", description = "Already existed (idempotent)",
                    content = @Content(schema = @Schema(implementation = ShortUrlResponse.class))),
            @ApiResponse(responseCode = "400", description = "Invalid or SSRF-prone URL / bad alias",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class),
                            examples = @ExampleObject(value = UNSAFE_URL_EXAMPLE))),
            @ApiResponse(responseCode = "409", description = "Alias already taken",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "429", description = "Rate limit exceeded (see Retry-After)",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class),
                            examples = @ExampleObject(value = RATE_LIMITED_EXAMPLE)))})
    @PostMapping("/api/v1/shorten")
    public ResponseEntity<ShortUrlResponse> shorten(
            @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(schema = @Schema(implementation = CreateShortUrlRequest.class),
                            examples = @ExampleObject(value = CREATE_REQUEST_EXAMPLE)))
            @Valid @RequestBody CreateShortUrlRequest request) {
        CreateShortUrlResult result = shortenService.create(
                new CreateShortUrlCommand(request.url(), request.alias(), request.expiresAt()));
        // managementToken is non-null only on a genuine create (201); omitted on idempotent 200.
        ShortUrlResponse body =
                ShortUrlResponse.of(result.url(), properties.baseUrl(), result.managementToken());
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(body);
    }

    @Operation(summary = "Resolve a short code and redirect",
            description = "302 to the original URL via the Location header.")
    @ApiResponses({
            @ApiResponse(responseCode = "302", description = "Redirect to the original URL",
                    content = @Content),
            @ApiResponse(responseCode = "404", description = "Unknown code",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "410", description = "Expired or deactivated",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class),
                            examples = @ExampleObject(value = GONE_EXAMPLE)))})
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

    @Operation(summary = "Soft-delete a short code",
            description = "Marks the code inactive (active=false) and evicts the cache. "
                    + "The code thereafter resolves to 410. Requires the per-URL management token "
                    + "(X-Management-Token header) returned when the URL was created.")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Deleted (no content)"),
            @ApiResponse(responseCode = "401", description = "Management token missing",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "403", description = "Management token invalid",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Unknown code",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class)))})
    @DeleteMapping("/api/v1/urls/{code:[0-9A-Za-z_-]{1,16}}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(
            @PathVariable String code,
            @RequestHeader(value = MANAGEMENT_TOKEN_HEADER, required = false) String managementToken) {
        shortenService.softDelete(code, managementToken);
    }
}
