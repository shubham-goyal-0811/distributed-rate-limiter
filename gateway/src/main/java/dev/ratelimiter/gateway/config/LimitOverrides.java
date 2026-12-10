package dev.ratelimiter.gateway.config;

import dev.ratelimiter.gateway.config.RateLimiterProperties.Limit;
import dev.ratelimiter.gateway.limiter.Tier;

import java.util.Map;
import java.util.Optional;

/**
 * One immutable snapshot of the limit overrides stored in Redis, keyed by scope.
 *
 * <p>A snapshot is replaced whole, never changed in place, so a request always sees one
 * consistent set of overrides, even while a reload is in progress.
 *
 * <p>Scopes are plain strings, the same strings used as Redis hash fields:
 * <pre>
 *   route:&lt;routeId&gt;:&lt;TIER&gt;              one tier on one route
 *   client:&lt;clientId&gt;                     one client on every route
 *   client:&lt;clientId&gt;:route:&lt;routeId&gt;    one client on one route
 * </pre>
 * Ids come from application.yml (route ids, client ids) and the admin API only accepts known
 * ids, so two different scopes can never produce the same string.
 */
public record LimitOverrides(Map<String, Limit> byScope) {

    public static final LimitOverrides NONE = new LimitOverrides(Map.of());

    public LimitOverrides {
        byScope = Map.copyOf(byScope);
    }

    public Optional<Limit> find(String scope) {
        return Optional.ofNullable(byScope.get(scope));
    }

    public static String routeScope(String routeId, Tier tier) {
        return "route:" + routeId + ":" + tier;
    }

    public static String clientScope(String clientId) {
        return "client:" + clientId;
    }

    public static String clientRouteScope(String clientId, String routeId) {
        return "client:" + clientId + ":route:" + routeId;
    }
}
