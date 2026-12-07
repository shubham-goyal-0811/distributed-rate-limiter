package dev.ratelimiter.gateway.config;

import dev.ratelimiter.gateway.limiter.Algorithm;
import dev.ratelimiter.gateway.limiter.Tier;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Map;

/**
 * Static defaults from application.yml. Dynamic per-client / per-route overrides
 * (stored in Redis) are layered on top of these in a later milestone.
 *
 * @param apiKeys API key -> client identity
 * @param tiers   default limit for each tier
 * @param routes  per-route overrides, keyed by gateway route id
 */
@ConfigurationProperties("ratelimiter")
public record RateLimiterProperties(
        Map<String, Client> apiKeys,
        Map<Tier, Limit> tiers,
        Map<String, RoutePolicy> routes) {

    public RateLimiterProperties {
        apiKeys = apiKeys == null ? Map.of() : Map.copyOf(apiKeys);
        tiers = tiers == null ? Map.of() : Map.copyOf(tiers);
        routes = routes == null ? Map.of() : Map.copyOf(routes);
    }

    public record Client(String id, Tier tier) {
    }

    /** {@code limit} requests per {@code period}. */
    public record Limit(long limit, Duration period) {
    }

    /**
     * @param algorithm algorithm for this route; null means the default
     * @param tiers     per-tier limit overrides for this route; missing tiers use the tier default
     */
    public record RoutePolicy(Algorithm algorithm, Map<Tier, Limit> tiers) {
        public RoutePolicy {
            tiers = tiers == null ? Map.of() : Map.copyOf(tiers);
        }
    }
}
