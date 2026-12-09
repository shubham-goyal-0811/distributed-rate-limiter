package dev.ratelimiter.gateway.limiter;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Sliding window counter: current fixed-window count plus the previous window's count weighted
 * by its overlap with the rolling window. O(1) memory, approximate (assumes the previous window's
 * requests were evenly spread). See {@code scripts/sliding_window_counter.lua}.
 */
@Component
public class SlidingWindowCounterRateLimiter extends LuaScriptRateLimiter {

    public SlidingWindowCounterRateLimiter(ReactiveStringRedisTemplate redis) {
        super(redis, "sliding_window_counter.lua", "swc");
    }

    @Override
    public Algorithm algorithm() {
        return Algorithm.SLIDING_WINDOW_COUNTER;
    }
}
