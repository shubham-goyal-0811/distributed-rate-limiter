package dev.ratelimiter.gateway.web;

import dev.ratelimiter.gateway.config.PolicyResolver;
import dev.ratelimiter.gateway.limiter.Algorithm;
import dev.ratelimiter.gateway.limiter.LimitPolicy;
import dev.ratelimiter.gateway.limiter.RateLimiter;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.io.buffer.DataBuffer;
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
 */
@Component
public class RateLimitGatewayFilterFactory extends AbstractGatewayFilterFactory<Object> {

    private final PolicyResolver policies;
    private final CallerResolver callers;
    private final Map<Algorithm, RateLimiter> limiters = new EnumMap<>(Algorithm.class);

    public RateLimitGatewayFilterFactory(PolicyResolver policies, CallerResolver callers, List<RateLimiter> limiters) {
        super(Object.class);
        this.policies = policies;
        this.callers = callers;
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

            return limiter.tryAcquire(routeId, caller.id(), policy).flatMap(decision -> {
                RateLimitHeaders.apply(exchange.getResponse().getHeaders(), decision);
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
