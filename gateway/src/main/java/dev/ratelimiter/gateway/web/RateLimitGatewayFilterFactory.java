package dev.ratelimiter.gateway.web;

import dev.ratelimiter.gateway.config.PolicyResolver;
import dev.ratelimiter.gateway.limiter.Algorithm;
import dev.ratelimiter.gateway.limiter.FailureMode;
import dev.ratelimiter.gateway.limiter.LimitPolicy;
import dev.ratelimiter.gateway.limiter.RateLimiter;
import dev.ratelimiter.gateway.limiter.RedisGuard;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

/**
 * Route filter {@code RateLimit}: identifies the caller (API key and/or client IP, per the
 * route's identity mode), resolves the policy for (route, tier), runs the configured algorithm
 * and either forwards the request or answers 429. Rate-limit headers are set on every
 * response, allowed or not.
 *
 * <p>When Redis can't answer, the route's {@link FailureMode} decides (see {@link RedisGuard}),
 * and the response says so in {@value #FALLBACK_HEADER}:
 * <ul>
 *   <li>FAIL_OPEN: forwarded, without RateLimit-* headers (there is no count to report);</li>
 *   <li>FAIL_CLOSED: 503 with Retry-After. Not 429: the caller didn't exceed anything;</li>
 *   <li>LOCAL_FALLBACK: this instance's in-memory decision, with its headers, 429 when over.</li>
 * </ul>
 */
@Component
public class RateLimitGatewayFilterFactory extends AbstractGatewayFilterFactory<Object> {

    public static final String FALLBACK_HEADER = "X-RateLimit-Fallback";

    private final PolicyResolver policies;
    private final CallerResolver callers;
    private final RedisGuard guard;
    private final Map<Algorithm, RateLimiter> limiters = new EnumMap<>(Algorithm.class);

    public RateLimitGatewayFilterFactory(PolicyResolver policies, CallerResolver callers, RedisGuard guard,
                                         List<RateLimiter> limiters) {
        super(Object.class);
        this.policies = policies;
        this.callers = callers;
        this.guard = guard;
        limiters.forEach(l -> this.limiters.put(l.algorithm(), l));
    }

    @Override
    public GatewayFilter apply(Object config) {
        return (exchange, chain) -> {
            String routeId = routeId(exchange);
            Caller caller = callers.resolve(exchange, policies.identityFor(routeId)).orElse(null);
            if (caller == null) {
                return writeJson(exchange.getResponse(), HttpStatus.UNAUTHORIZED,
                        "{\"error\":\"unauthorized\",\"message\":\"Missing or unknown "
                                + CallerResolver.API_KEY_HEADER + "\"}");
            }

            LimitPolicy policy = policies.resolve(routeId, caller.clientId(), caller.tier());
            RateLimiter limiter = limiters.get(policy.algorithm());
            if (limiter == null) {
                return Mono.error(new IllegalStateException("No limiter for algorithm " + policy.algorithm()));
            }

            FailureMode failureMode = policies.failureModeFor(routeId);
            return guard.tryAcquire(limiter, routeId, caller.id(), policy, failureMode).flatMap(decision -> {
                HttpHeaders headers = exchange.getResponse().getHeaders();
                if (decision.fallback() != null) {
                    headers.set(FALLBACK_HEADER, decision.fallback().name());
                }
                if (decision.fallback() == FailureMode.FAIL_CLOSED) {
                    headers.set(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfterSeconds()));
                    return writeJson(exchange.getResponse(), HttpStatus.SERVICE_UNAVAILABLE,
                            "{\"error\":\"rate_limiter_unavailable\",\"message\":\"Rate limiting is unavailable\","
                                    + "\"retryAfterSeconds\":" + decision.retryAfterSeconds() + "}");
                }
                if (decision.fallback() != FailureMode.FAIL_OPEN) {
                    RateLimitHeaders.apply(headers, decision);
                }
                if (decision.allowed()) {
                    return chain.filter(exchange);
                }
                return writeJson(exchange.getResponse(), HttpStatus.TOO_MANY_REQUESTS,
                        "{\"error\":\"rate_limited\",\"message\":\"Rate limit exceeded\",\"retryAfterSeconds\":"
                                + decision.retryAfterSeconds() + "}");
            });
        };
    }

    private static String routeId(ServerWebExchange exchange) {
        Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
        return route != null ? route.getId() : "unknown";
    }

    private static Mono<Void> writeJson(ServerHttpResponse response, HttpStatus status, String json) {
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        DataBuffer body = response.bufferFactory().wrap(json.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(body));
    }
}
