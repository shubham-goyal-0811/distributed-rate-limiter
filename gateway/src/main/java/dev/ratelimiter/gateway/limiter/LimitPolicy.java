package dev.ratelimiter.gateway.limiter;

import java.time.Duration;

/** The effective limit for one (route, client) pair: {@code limit} requests per {@code period}. */
public record LimitPolicy(Algorithm algorithm, long limit, Duration period) {

    public LimitPolicy {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be > 0");
        }
        if (period == null || period.isZero() || period.isNegative()) {
            throw new IllegalArgumentException("period must be > 0");
        }
    }
}
