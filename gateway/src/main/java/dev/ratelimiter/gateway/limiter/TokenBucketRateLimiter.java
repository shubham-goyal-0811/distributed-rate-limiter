package dev.ratelimiter.gateway.limiter;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/**
 * Token bucket: capacity = policy limit, refilled continuously at limit/period.
 * Allows bursts up to capacity, then smooths to the refill rate.
 *
 * <p>All state lives in one Redis hash per (route, client); see {@code scripts/token_bucket.lua}
 * for the script contract. The script is executed with EVALSHA (Spring Data Redis sends the
 * SHA1 first and falls back to EVAL only on NOSCRIPT, e.g. after a Redis restart).
 */
@Component
public class TokenBucketRateLimiter implements RateLimiter {

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static final RedisScript<List<Long>> SCRIPT =
            RedisScript.of(new ClassPathResource("scripts/token_bucket.lua"), (Class) List.class);

    private final ReactiveStringRedisTemplate redis;

    public TokenBucketRateLimiter(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public Algorithm algorithm() {
        return Algorithm.TOKEN_BUCKET;
    }

    @Override
    public Mono<Decision> tryAcquire(String routeId, String clientId, LimitPolicy policy) {
        double refillPerSecond = policy.limit() * 1000.0 / policy.period().toMillis();
        List<String> args = List.of(
                Long.toString(policy.limit()),
                Double.toString(refillPerSecond),
                "1");

        return redis.execute(SCRIPT, List.of(key(routeId, clientId)), args)
                // A multi-bulk reply may arrive split across emissions; flatten to one list.
                .reduce(new ArrayList<Long>(), (acc, part) -> {
                    acc.addAll(part);
                    return acc;
                })
                .map(r -> toDecision(policy.limit(), r));
    }

    /**
     * Key scheme: {@code rl:{<routeId>:<clientId>}:<algorithm>}. The braces are a Redis Cluster
     * hash tag: every key for one (route, client) hashes to the same slot, which multi-key
     * algorithms need for their Lua script to be legal on a cluster.
     */
    static String key(String routeId, String clientId) {
        return "rl:{" + routeId + ":" + clientId + "}:tb";
    }

    private static Decision toDecision(long limit, List<Long> r) {
        boolean allowed = r.get(0) == 1L;
        long remaining = Math.max(0, r.get(1));
        long retryAfterSeconds = allowed ? 0 : Math.max(1, ceilSeconds(r.get(2)));
        long resetSeconds = ceilSeconds(r.get(3));
        return new Decision(allowed, limit, remaining, resetSeconds, retryAfterSeconds);
    }

    private static long ceilSeconds(long millis) {
        return (Math.max(0, millis) + 999) / 1000;
    }
}
