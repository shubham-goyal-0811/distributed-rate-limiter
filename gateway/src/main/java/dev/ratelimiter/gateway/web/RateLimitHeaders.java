package dev.ratelimiter.gateway.web;

import dev.ratelimiter.gateway.limiter.Decision;
import org.springframework.http.HttpHeaders;

/**
 * Response headers in the style of the IETF draft "RateLimit header fields for HTTP"
 * (RateLimit-Limit / -Remaining / -Reset, values in requests and delta-seconds).
 */
public final class RateLimitHeaders {

    public static final String LIMIT = "RateLimit-Limit";
    public static final String REMAINING = "RateLimit-Remaining";
    public static final String RESET = "RateLimit-Reset";

    private RateLimitHeaders() {
    }

    public static void apply(HttpHeaders headers, Decision decision) {
        headers.set(LIMIT, Long.toString(decision.limit()));
        headers.set(REMAINING, Long.toString(Math.max(0, decision.remaining())));
        headers.set(RESET, Long.toString(decision.resetSeconds()));
        if (!decision.allowed()) {
            headers.set(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfterSeconds()));
        }
    }
}
