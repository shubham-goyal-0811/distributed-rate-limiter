package dev.ratelimiter.gateway.admin;

import dev.ratelimiter.gateway.config.LimitOverrides;
import dev.ratelimiter.gateway.config.RateLimiterProperties;
import dev.ratelimiter.gateway.config.RateLimiterProperties.Limit;
import dev.ratelimiter.gateway.limiter.Tier;
import dev.ratelimiter.gateway.overrides.OverrideStore;
import dev.ratelimiter.gateway.overrides.OverrideSync;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * {@code /admin/limits}: view and change limit overrides at runtime, without a restart.
 *
 * <pre>
 *   GET    /admin/limits                                       every override, by scope
 *   PUT    /admin/limits/routes/{routeId}/tiers/{tier}         one tier on one route
 *   PUT    /admin/limits/clients/{clientId}                    one client, every route
 *   PUT    /admin/limits/clients/{clientId}/routes/{routeId}   one client, one route
 *   DELETE (same paths)                                        back to the next level down
 * </pre>
 * PUT body: {@code {"limit": 50, "period": "1m"}}. The period takes Spring's duration forms
 * ({@code 30s}, {@code 1m}, {@code 1h}) or ISO-8601 ({@code PT1M}).
 *
 * <p>Changes go to Redis and are published to every instance. This instance reloads before
 * answering, so a request sent to it right after a 200 already uses the new limit; other
 * instances follow within milliseconds (see {@link OverrideSync}).
 *
 * <p>Clients are addressed by client id (e.g. {@code demo-free}), never by API key, so keys
 * never appear in URLs or logs. Only route and client ids from application.yml are accepted:
 * an override for a typo would otherwise be stored and silently never apply.
 * Access is guarded by {@link AdminTokenFilter}.
 */
@RestController
@RequestMapping("/admin/limits")
public class AdminLimitsController {

    private final OverrideStore store;
    private final OverrideSync sync;
    private final RouteLocator routes;
    private final RateLimiterProperties properties;

    public AdminLimitsController(OverrideStore store, OverrideSync sync, RouteLocator routes,
                                 RateLimiterProperties properties) {
        this.store = store;
        this.sync = sync;
        this.routes = routes;
        this.properties = properties;
    }

    /** Read from Redis, not this instance's copy: shows what every instance converges to. */
    @GetMapping
    public Mono<Map<String, LimitBody>> list() {
        return store.loadAll().map(overrides -> {
            Map<String, LimitBody> view = new TreeMap<>();
            overrides.byScope().forEach((scope, limit) -> view.put(scope, LimitBody.of(limit)));
            return view;
        });
    }

    @PutMapping("/routes/{routeId}/tiers/{tier}")
    public Mono<ResponseEntity<?>> putRouteTier(@PathVariable String routeId, @PathVariable String tier,
                                                @RequestBody LimitBody body) {
        return routeTierScope(routeId, tier).flatMap(scope -> put(scope, body));
    }

    @DeleteMapping("/routes/{routeId}/tiers/{tier}")
    public Mono<ResponseEntity<?>> deleteRouteTier(@PathVariable String routeId, @PathVariable String tier) {
        return routeTierScope(routeId, tier).flatMap(this::delete);
    }

    @PutMapping("/clients/{clientId}")
    public Mono<ResponseEntity<?>> putClient(@PathVariable String clientId, @RequestBody LimitBody body) {
        return clientScope(clientId).flatMap(scope -> put(scope, body));
    }

    @DeleteMapping("/clients/{clientId}")
    public Mono<ResponseEntity<?>> deleteClient(@PathVariable String clientId) {
        return clientScope(clientId).flatMap(this::delete);
    }

    @PutMapping("/clients/{clientId}/routes/{routeId}")
    public Mono<ResponseEntity<?>> putClientRoute(@PathVariable String clientId, @PathVariable String routeId,
                                                  @RequestBody LimitBody body) {
        return clientRouteScope(clientId, routeId).flatMap(scope -> put(scope, body));
    }

    @DeleteMapping("/clients/{clientId}/routes/{routeId}")
    public Mono<ResponseEntity<?>> deleteClientRoute(@PathVariable String clientId, @PathVariable String routeId) {
        return clientRouteScope(clientId, routeId).flatMap(this::delete);
    }

    // --- scope validation: each emits the scope string, or fails with an HTTP error ---

    private Mono<String> routeTierScope(String routeId, String tierName) {
        Tier tier;
        try {
            tier = Tier.valueOf(tierName.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Mono.error(new AdminError(HttpStatus.BAD_REQUEST, "Unknown tier: " + tierName));
        }
        return knownRoute(routeId).thenReturn(LimitOverrides.routeScope(routeId, tier));
    }

    private Mono<String> clientScope(String clientId) {
        return knownClient(clientId).thenReturn(LimitOverrides.clientScope(clientId));
    }

    private Mono<String> clientRouteScope(String clientId, String routeId) {
        return knownClient(clientId).then(knownRoute(routeId))
                .thenReturn(LimitOverrides.clientRouteScope(clientId, routeId));
    }

    private Mono<Void> knownRoute(String routeId) {
        return routes.getRoutes().any(route -> route.getId().equals(routeId))
                .flatMap(known -> known ? Mono.empty()
                        : Mono.error(new AdminError(HttpStatus.NOT_FOUND, "Unknown route: " + routeId)));
    }

    private Mono<Void> knownClient(String clientId) {
        boolean known = properties.apiKeys().values().stream().anyMatch(c -> c.id().equals(clientId));
        return known ? Mono.empty() : Mono.error(new AdminError(HttpStatus.NOT_FOUND, "Unknown client: " + clientId));
    }

    // --- writes ---

    private Mono<ResponseEntity<?>> put(String scope, LimitBody body) {
        Limit limit = body.toLimit();
        return store.put(scope, limit)
                .then(sync.reload())
                .thenReturn(ResponseEntity.ok(Map.of("scope", scope, "limit", limit.limit(),
                        "period", limit.period().toString())));
    }

    private Mono<ResponseEntity<?>> delete(String scope) {
        return store.remove(scope).flatMap(removed -> removed
                ? sync.reload().thenReturn(ResponseEntity.noContent().build())
                : Mono.error(new AdminError(HttpStatus.NOT_FOUND, "No override for " + scope)));
    }

    @ExceptionHandler(AdminError.class)
    public ResponseEntity<Map<String, String>> handle(AdminError e) {
        return ResponseEntity.status(e.status)
                .body(Map.of("error", e.status.name().toLowerCase(Locale.ROOT), "message", e.getMessage()));
    }

    /**
     * Request and response body.
     *
     * @param limit  requests allowed per period, > 0
     * @param period e.g. {@code 30s}, {@code 1m}, {@code PT1M}; > 0
     */
    public record LimitBody(Long limit, String period) {

        static LimitBody of(Limit limit) {
            return new LimitBody(limit.limit(), limit.period().toString());
        }

        Limit toLimit() {
            if (limit == null || limit <= 0) {
                throw new AdminError(HttpStatus.BAD_REQUEST, "limit must be a number > 0");
            }
            Duration parsed;
            try {
                parsed = period == null ? null : DurationStyle.detectAndParse(period);
            } catch (IllegalArgumentException e) {
                parsed = null;
            }
            if (parsed == null || parsed.toMillis() <= 0) {
                throw new AdminError(HttpStatus.BAD_REQUEST,
                        "period must be a duration of at least 1 ms, e.g. 30s, 1m, PT1M");
            }
            return new Limit(limit, parsed);
        }
    }

    static final class AdminError extends RuntimeException {
        final HttpStatus status;

        AdminError(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }
    }
}
