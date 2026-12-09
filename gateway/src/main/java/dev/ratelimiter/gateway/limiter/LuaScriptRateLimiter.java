package dev.ratelimiter.gateway.limiter;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/**
 * A rate limiter whose whole check-and-consume is one Lua script in Redis.
 *
 * <p>Every script under {@code scripts/} shares one contract, so this class does all the Java work:
 * <pre>
 *   KEYS[1]  the caller's state key: rl:{route:caller}:suffix
 *   ARGV[1]  limit       requests allowed per period
 *   ARGV[2]  period_ms   period length in milliseconds
 *   ARGV[3]  requested   cost of this request (always 1 today)
 *   returns  {allowed (1|0), remaining, retry_after_ms, reset_ms}
 * </pre>
 * Scripts run with EVALSHA: Spring Data Redis sends the script's SHA1 and falls back to EVAL only
 * on NOSCRIPT (e.g. after a Redis restart).
 */
public abstract class LuaScriptRateLimiter implements RateLimiter {

    private final ReactiveStringRedisTemplate redis;
    private final RedisScript<List<Long>> script;
    private final String keySuffix;

    @SuppressWarnings({"unchecked", "rawtypes"})
    protected LuaScriptRateLimiter(ReactiveStringRedisTemplate redis, String scriptFile, String keySuffix) {
        this.redis = redis;
        this.script = RedisScript.of(new ClassPathResource("scripts/" + scriptFile), (Class) List.class);
        this.keySuffix = keySuffix;
    }

    @Override
    public Mono<Decision> tryAcquire(String routeId, String clientId, LimitPolicy policy) {
        List<String> args = List.of(
                Long.toString(policy.limit()),
                Long.toString(policy.period().toMillis()),
                "1");

        return redis.execute(script, List.of(key(routeId, clientId)), args)
                // A multi-bulk reply may arrive split across emissions; flatten to one list.
                .reduce(new ArrayList<Long>(), (acc, part) -> {
                    acc.addAll(part);
                    return acc;
                })
                .map(r -> toDecision(policy.limit(), r));
    }

    /**
     * Key scheme: {@code rl:{<routeId>:<clientId>}:<algorithm suffix>}. The braces are a Redis
     * Cluster hash tag: only the part inside is hashed, so all keys for one (route, client) land
     * in the same slot. The suffix keeps algorithms apart: switching a route's algorithm never
     * reads another algorithm's data structure.
     */
    String key(String routeId, String clientId) {
        return "rl:{" + routeId + ":" + clientId + "}:" + keySuffix;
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
