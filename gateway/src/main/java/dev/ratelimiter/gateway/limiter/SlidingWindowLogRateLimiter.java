package dev.ratelimiter.gateway.limiter;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Sliding window log: a sorted set of admission timestamps. Exact over any rolling window,
 * at the cost of O(limit) memory per caller. See {@code scripts/sliding_window_log.lua}.
 */
@Component
public class SlidingWindowLogRateLimiter extends LuaScriptRateLimiter {

    public SlidingWindowLogRateLimiter(ReactiveStringRedisTemplate redis) {
        super(redis, "sliding_window_log.lua", "swl");
    }

    @Override
    public Algorithm algorithm() {
        return Algorithm.SLIDING_WINDOW_LOG;
    }
}
