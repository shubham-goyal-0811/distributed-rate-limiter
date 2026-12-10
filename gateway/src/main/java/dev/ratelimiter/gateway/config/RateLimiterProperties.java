package dev.ratelimiter.gateway.config;

import dev.ratelimiter.gateway.limiter.Algorithm;
import dev.ratelimiter.gateway.limiter.FailureMode;
import dev.ratelimiter.gateway.limiter.Tier;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Map;

/**
 * Static defaults from application.yml. Dynamic per-client / per-route overrides
 * (stored in Redis) are layered on top of these in a later milestone.
 *
 * @param apiKeys        API key -> client identity
 * @param tiers          default limit for each tier
 * @param routes         per-route overrides, keyed by gateway route id
 * @param trustedProxies number of reverse proxies in front of the gateway that append to
 *                       X-Forwarded-For (nginx = 1). 0 ignores the header entirely: only safe
 *                       default, since a client can send any X-Forwarded-For it likes.
 */
@ConfigurationProperties("ratelimiter")
public record RateLimiterProperties(
        Map<String, Client> apiKeys,
        Map<Tier, Limit> tiers,
        Map<String, RoutePolicy> routes,
        int trustedProxies) {

    public RateLimiterProperties {
        apiKeys = apiKeys == null ? Map.of() : Map.copyOf(apiKeys);
        tiers = tiers == null ? Map.of() : Map.copyOf(tiers);
        routes = routes == null ? Map.of() : Map.copyOf(routes);
        if (trustedProxies < 0) {
            throw new IllegalArgumentException("ratelimiter.trusted-proxies must be >= 0");
        }
    }

    public record Client(String id, Tier tier) {
    }

    /** {@code limit} requests per {@code period}. */
    public record Limit(long limit, Duration period) {
    }

    /**
     * @param algorithm   algorithm for this route; null means the default
     * @param identity    how callers are identified on this route; null means API_KEY
     * @param tiers       per-tier limit overrides for this route; missing tiers use the tier default
     * @param failureMode what to do when Redis can't answer; null means FAIL_OPEN
     */
    public record RoutePolicy(Algorithm algorithm, IdentityMode identity, Map<Tier, Limit> tiers,
                              FailureMode failureMode) {
        public RoutePolicy {
            tiers = tiers == null ? Map.of() : Map.copyOf(tiers);
        }
    }
}
