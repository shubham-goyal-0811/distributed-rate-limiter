package dev.ratelimiter.gateway.config;

import dev.ratelimiter.gateway.config.RateLimiterProperties.Client;
import dev.ratelimiter.gateway.config.RateLimiterProperties.Limit;
import dev.ratelimiter.gateway.config.RateLimiterProperties.RoutePolicy;
import dev.ratelimiter.gateway.limiter.Algorithm;
import dev.ratelimiter.gateway.limiter.LimitPolicy;
import dev.ratelimiter.gateway.limiter.Tier;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Optional;

/**
 * Resolves who a caller is and which limit applies to them on a route.
 * Precedence (most specific wins): route+tier override, then tier default.
 */
@Component
public class PolicyResolver {

    static final Algorithm DEFAULT_ALGORITHM = Algorithm.TOKEN_BUCKET;
    static final IdentityMode DEFAULT_IDENTITY = IdentityMode.API_KEY;

    private final RateLimiterProperties properties;

    public PolicyResolver(RateLimiterProperties properties) {
        // Fail at startup, not on the first request from an unlucky tier.
        Arrays.stream(Tier.values())
                .filter(tier -> !properties.tiers().containsKey(tier))
                .findFirst()
                .ifPresent(tier -> {
                    throw new IllegalStateException("Missing default limit: ratelimiter.tiers." + tier);
                });
        this.properties = properties;
    }

    public Optional<Client> clientFor(String apiKey) {
        return apiKey == null ? Optional.empty() : Optional.ofNullable(properties.apiKeys().get(apiKey));
    }

    public IdentityMode identityFor(String routeId) {
        RoutePolicy route = properties.routes().get(routeId);
        return route != null && route.identity() != null ? route.identity() : DEFAULT_IDENTITY;
    }

    public LimitPolicy resolve(String routeId, Tier tier) {
        RoutePolicy route = properties.routes().get(routeId);

        Algorithm algorithm = route != null && route.algorithm() != null ? route.algorithm() : DEFAULT_ALGORITHM;
        Limit limit = route != null && route.tiers().containsKey(tier)
                ? route.tiers().get(tier)
                : properties.tiers().get(tier);

        return new LimitPolicy(algorithm, limit.limit(), limit.period());
    }
}
