package dev.ratelimiter.gateway.config;

import dev.ratelimiter.gateway.config.RateLimiterProperties.Client;
import dev.ratelimiter.gateway.config.RateLimiterProperties.Limit;
import dev.ratelimiter.gateway.config.RateLimiterProperties.RoutePolicy;
import dev.ratelimiter.gateway.limiter.Algorithm;
import dev.ratelimiter.gateway.limiter.FailureMode;
import dev.ratelimiter.gateway.limiter.LimitPolicy;
import dev.ratelimiter.gateway.limiter.Tier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Optional;

import static dev.ratelimiter.gateway.config.LimitOverrides.clientRouteScope;
import static dev.ratelimiter.gateway.config.LimitOverrides.clientScope;
import static dev.ratelimiter.gateway.config.LimitOverrides.routeScope;

/**
 * Resolves who a caller is and which limit applies to them on a route.
 *
 * <p>Limit precedence, most specific first:
 * <ol>
 *   <li>client + route override (Redis)</li>
 *   <li>client override, any route (Redis)</li>
 *   <li>route + tier override (Redis)</li>
 *   <li>route + tier override (application.yml)</li>
 *   <li>tier default (application.yml)</li>
 * </ol>
 * Only the limit and period are dynamic. A route's algorithm and identity mode stay in
 * application.yml: switching algorithm at runtime would orphan every caller's state.
 */
@Component
public class PolicyResolver {

    static final Algorithm DEFAULT_ALGORITHM = Algorithm.TOKEN_BUCKET;
    static final IdentityMode DEFAULT_IDENTITY = IdentityMode.API_KEY;
    /** A limiter outage should not become an API outage unless a route opts in to that. */
    static final FailureMode DEFAULT_FAILURE_MODE = FailureMode.FAIL_OPEN;

    private final RateLimiterProperties properties;
    private final OverrideSource overrides;

    @Autowired
    public PolicyResolver(RateLimiterProperties properties, OverrideSource overrides) {
        // Fail at startup, not on the first request from an unlucky tier.
        Arrays.stream(Tier.values())
                .filter(tier -> !properties.tiers().containsKey(tier))
                .findFirst()
                .ifPresent(tier -> {
                    throw new IllegalStateException("Missing default limit: ratelimiter.tiers." + tier);
                });
        this.properties = properties;
        this.overrides = overrides;
    }

    /** Static configuration only, no Redis overrides. */
    public PolicyResolver(RateLimiterProperties properties) {
        this(properties, OverrideSource.NONE);
    }

    public Optional<Client> clientFor(String apiKey) {
        return apiKey == null ? Optional.empty() : Optional.ofNullable(properties.apiKeys().get(apiKey));
    }

    public IdentityMode identityFor(String routeId) {
        RoutePolicy route = properties.routes().get(routeId);
        return route != null && route.identity() != null ? route.identity() : DEFAULT_IDENTITY;
    }

    public FailureMode failureModeFor(String routeId) {
        RoutePolicy route = properties.routes().get(routeId);
        return route != null && route.failureMode() != null ? route.failureMode() : DEFAULT_FAILURE_MODE;
    }

    /** For a caller without a client id (identified by IP). */
    public LimitPolicy resolve(String routeId, Tier tier) {
        return resolve(routeId, null, tier);
    }

    /**
     * @param clientId the API-key client's id, or null for a caller identified by IP; client
     *                 overrides only apply to callers with a client id
     */
    public LimitPolicy resolve(String routeId, String clientId, Tier tier) {
        RoutePolicy route = properties.routes().get(routeId);
        // Read the snapshot once, so every lookup below sees the same set of overrides.
        LimitOverrides dynamic = overrides.current();

        Optional<Limit> clientLimit = clientId == null ? Optional.empty()
                : dynamic.find(clientRouteScope(clientId, routeId))
                        .or(() -> dynamic.find(clientScope(clientId)));

        Limit limit = clientLimit
                .or(() -> dynamic.find(routeScope(routeId, tier)))
                .or(() -> route != null ? Optional.ofNullable(route.tiers().get(tier)) : Optional.empty())
                .orElseGet(() -> properties.tiers().get(tier));

        Algorithm algorithm = route != null && route.algorithm() != null ? route.algorithm() : DEFAULT_ALGORITHM;
        return new LimitPolicy(algorithm, limit.limit(), limit.period());
    }
}
