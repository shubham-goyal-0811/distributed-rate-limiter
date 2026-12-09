package dev.ratelimiter.gateway.limiter;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Token bucket: capacity = limit, refilled continuously at limit/period.
 * Allows bursts up to capacity, then smooths to the refill rate. See {@code scripts/token_bucket.lua}.
 */
@Component
public class TokenBucketRateLimiter extends LuaScriptRateLimiter {

    public TokenBucketRateLimiter(ReactiveStringRedisTemplate redis) {
        super(redis, "token_bucket.lua", "tb");
    }

    @Override
    public Algorithm algorithm() {
        return Algorithm.TOKEN_BUCKET;
    }
}
