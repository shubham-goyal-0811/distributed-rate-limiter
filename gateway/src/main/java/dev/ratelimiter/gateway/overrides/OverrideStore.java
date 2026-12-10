package dev.ratelimiter.gateway.overrides;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ratelimiter.gateway.config.LimitOverrides;
import dev.ratelimiter.gateway.config.RateLimiterProperties.Limit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveHashOperations;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;

/**
 * The limit overrides in Redis: the one place every gateway instance reads them from.
 *
 * <pre>
 *   HASH    rl:config:overrides   field = scope (see LimitOverrides), value = {"limit":50,"period":"PT1M"}
 *   CHANNEL rl:config:changed     message = the scope that changed (informational only)
 * </pre>
 *
 * Every change writes the hash first, then publishes. The hash is the source of truth; the
 * message only says "reload now". A subscriber always reloads the whole hash, so it never
 * matters which message it got, or if two arrive out of order. The hash holds one entry per
 * override an operator created, so reading it whole is cheap.
 *
 * <p>Override keys have no TTL on purpose: they are configuration, not per-caller state.
 */
@Component
public class OverrideStore {

    public static final String HASH = "rl:config:overrides";
    public static final String CHANNEL = "rl:config:changed";

    private static final Logger log = LoggerFactory.getLogger(OverrideStore.class);

    private final ReactiveStringRedisTemplate redis;
    private final ReactiveHashOperations<String, String, String> hash;
    private final ObjectMapper json = new ObjectMapper();

    public OverrideStore(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
        this.hash = redis.opsForHash();
    }

    /** Reads every override. Entries that do not parse are skipped and logged, not fatal. */
    public Mono<LimitOverrides> loadAll() {
        return hash.entries(HASH)
                .collect(HashMap<String, Limit>::new, (acc, entry) -> {
                    Limit limit = decode(entry.getKey(), entry.getValue());
                    if (limit != null) {
                        acc.put(entry.getKey(), limit);
                    }
                })
                .map(LimitOverrides::new);
    }

    /** Creates or replaces the override for {@code scope} and tells every instance to reload. */
    public Mono<Void> put(String scope, Limit limit) {
        return hash.put(HASH, scope, encode(limit))
                .then(redis.convertAndSend(CHANNEL, scope))
                .then();
    }

    /** Removes the override for {@code scope}; emits false if there was none. */
    public Mono<Boolean> remove(String scope) {
        return hash.remove(HASH, scope).flatMap(removed -> removed > 0
                ? redis.convertAndSend(CHANNEL, scope).thenReturn(true)
                : Mono.just(false));
    }

    private String encode(Limit limit) {
        try {
            return json.writeValueAsString(new StoredLimit(limit.limit(), limit.period().toString()));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e); // two plain fields: cannot happen
        }
    }

    /** Null for anything malformed, e.g. a value edited by hand with redis-cli. */
    private Limit decode(String scope, String value) {
        try {
            StoredLimit stored = json.readValue(value, StoredLimit.class);
            Duration period = Duration.parse(stored.period());
            if (stored.limit() <= 0 || period.toMillis() <= 0) {
                throw new IllegalArgumentException("limit and period must be > 0");
            }
            return new Limit(stored.limit(), period);
        } catch (JsonProcessingException | DateTimeParseException | IllegalArgumentException | NullPointerException e) {
            log.warn("Ignoring malformed override {} = {}: {}", scope, value, e.getMessage());
            return null;
        }
    }

    /** Wire format in Redis. The period is ISO-8601 (PT1M) so it reads the same in redis-cli. */
    record StoredLimit(long limit, String period) {
    }
}
