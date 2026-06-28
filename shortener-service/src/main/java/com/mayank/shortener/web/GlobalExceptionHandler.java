package com.mayank.shortener.web;

import com.mayank.shortener.domain.AliasAlreadyExistsException;
import com.mayank.shortener.domain.InvalidAliasException;
import com.mayank.shortener.domain.InvalidUrlException;
import com.mayank.shortener.domain.ManagementTokenInvalidException;
import com.mayank.shortener.domain.ManagementTokenRequiredException;
import com.mayank.shortener.domain.ShortCodeGoneException;
import com.mayank.shortener.domain.ShortCodeNotFoundException;
import com.mayank.shortener.domain.UnsafeUrlException;
import com.mayank.shortener.ratelimit.RateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps every exception to the single {@link ErrorResponse} contract. Client-facing
 * messages are safe and generic; stack traces and framework exception types never
 * leave the server. Unexpected errors are logged server-side with full detail.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final Clock clock;

    public GlobalExceptionHandler(Clock clock) {
        this.clock = clock;
    }

    @ExceptionHandler(InvalidUrlException.class)
    public ResponseEntity<ErrorResponse> handleInvalidUrl(InvalidUrlException ex, HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "INVALID_URL", ex.getMessage(), request);
    }

    @ExceptionHandler(UnsafeUrlException.class)
    public ResponseEntity<ErrorResponse> handleUnsafeUrl(UnsafeUrlException ex, HttpServletRequest request) {
        // Log the offending host server-side; do not echo it to the client.
        log.warn("Rejected SSRF-prone URL host: {}", ex.host());
        return build(HttpStatus.BAD_REQUEST, "UNSAFE_URL", ex.getMessage(), request);
    }

    @ExceptionHandler(InvalidAliasException.class)
    public ResponseEntity<ErrorResponse> handleInvalidAlias(InvalidAliasException ex, HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "INVALID_ALIAS", ex.getMessage(), request);
    }

    @ExceptionHandler(AliasAlreadyExistsException.class)
    public ResponseEntity<ErrorResponse> handleAliasExists(AliasAlreadyExistsException ex, HttpServletRequest request) {
        return build(HttpStatus.CONFLICT, "ALIAS_ALREADY_EXISTS", ex.getMessage(), request);
    }

    @ExceptionHandler(ShortCodeNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleNotFound(ShortCodeNotFoundException ex, HttpServletRequest request) {
        return build(HttpStatus.NOT_FOUND, "NOT_FOUND", ex.getMessage(), request);
    }

    @ExceptionHandler(ShortCodeGoneException.class)
    public ResponseEntity<ErrorResponse> handleGone(ShortCodeGoneException ex, HttpServletRequest request) {
        return build(HttpStatus.GONE, "GONE", ex.getMessage(), request);
    }

    @ExceptionHandler(ManagementTokenRequiredException.class)
    public ResponseEntity<ErrorResponse> handleTokenRequired(ManagementTokenRequiredException ex,
                                                             HttpServletRequest request) {
        return build(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", ex.getMessage(), request);
    }

    @ExceptionHandler(ManagementTokenInvalidException.class)
    public ResponseEntity<ErrorResponse> handleTokenInvalid(ManagementTokenInvalidException ex,
                                                            HttpServletRequest request) {
        return build(HttpStatus.FORBIDDEN, "FORBIDDEN", ex.getMessage(), request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleBeanValidation(MethodArgumentNotValidException ex,
                                                              HttpServletRequest request) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .orElse("Request validation failed");
        return build(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", message, request);
    }

    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<ErrorResponse> handleRateLimited(RateLimitExceededException ex,
                                                           HttpServletRequest request) {
        ErrorResponse body = new ErrorResponse(
                Instant.now(clock), HttpStatus.TOO_MANY_REQUESTS.value(),
                "RATE_LIMITED", "Too many requests", request.getRequestURI());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.retryAfterSeconds()))
                .body(body);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadable(HttpMessageNotReadableException ex,
                                                          HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "Request body is malformed", request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpected(Exception ex, HttpServletRequest request) {
        log.error("Unhandled exception for {} {}", request.getMethod(), request.getRequestURI(), ex);
        return build(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "An unexpected error occurred", request);
    }

    private ResponseEntity<ErrorResponse> build(HttpStatus status, String errorCode, String message,
                                                HttpServletRequest request) {
        ErrorResponse body = new ErrorResponse(
                Instant.now(clock), status.value(), errorCode, message, request.getRequestURI());
        return ResponseEntity.status(status).body(body);
    }
}
