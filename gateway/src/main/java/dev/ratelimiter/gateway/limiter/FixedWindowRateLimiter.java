package dev.ratelimiter.gateway.limiter;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Fixed window: at most limit requests per epoch-aligned window of one period.
 * Cheapest and exact within a window, but allows up to 2x limit across a boundary.
 * See {@code scripts/fixed_window.lua}.
 */
@Component
public class FixedWindowRateLimiter extends LuaScriptRateLimiter {

    public FixedWindowRateLimiter(ReactiveStringRedisTemplate redis) {
        super(redis, "fixed_window.lua", "fw");
    }

    @Override
    public Algorithm algorithm() {
        return Algorithm.FIXED_WINDOW;
    }
}
