package com.mayank.shortener.ratelimit;

import io.github.bucket4j.ConsumptionProbe;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Applies per-client rate limiting to POST requests on the mapped path. On
 * exhaustion it throws {@link RateLimitExceededException}, which the global
 * handler renders as 429 + {@code Retry-After} using the standard error contract.
 *
 * <h2>Client key strategy</h2>
 * The key is the direct socket address ({@code getRemoteAddr()}) — correct when
 * clients connect to the app directly. <strong>Behind a proxy/load balancer</strong>
 * that address is the proxy's, so all clients would share one bucket; there you'd
 * derive the key from a trusted {@code X-Forwarded-For}/{@code Forwarded} header
 * (only as far back as your own proxies) or, better, from the authenticated
 * principal once auth exists.
 */
@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private final RateLimiter rateLimiter;
    private final Counter rejectedCounter;

    public RateLimitInterceptor(RateLimiter rateLimiter, MeterRegistry meterRegistry) {
        this.rateLimiter = rateLimiter;
        // Pre-register so the metric is visible (at 0) before the first rejection.
        this.rejectedCounter = meterRegistry.counter("shortener.ratelimit.rejected");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!rateLimiter.isEnabled() || !HttpMethod.POST.matches(request.getMethod())) {
            return true;
        }
        ConsumptionProbe probe = rateLimiter.tryConsume(clientKey(request));
        if (probe.isConsumed()) {
            return true;
        }
        rejectedCounter.increment();
        long retryAfterSeconds = Math.max(1L,
                (long) Math.ceil(probe.getNanosToWaitForRefill() / 1_000_000_000.0));
        throw new RateLimitExceededException(retryAfterSeconds);
    }

    private static String clientKey(HttpServletRequest request) {
        return request.getRemoteAddr();
    }
}
