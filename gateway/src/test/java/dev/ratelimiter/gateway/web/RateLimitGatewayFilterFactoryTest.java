package dev.ratelimiter.gateway.web;

import dev.ratelimiter.gateway.config.PolicyResolver;
import dev.ratelimiter.gateway.config.RateLimiterProperties;
import dev.ratelimiter.gateway.config.RateLimiterProperties.Client;
import dev.ratelimiter.gateway.config.RateLimiterProperties.Limit;
import dev.ratelimiter.gateway.config.RateLimiterProperties.RoutePolicy;
import dev.ratelimiter.gateway.limiter.Algorithm;
import dev.ratelimiter.gateway.limiter.Decision;
import dev.ratelimiter.gateway.limiter.FailureMode;
import dev.ratelimiter.gateway.limiter.LocalFallbackLimiter;
import dev.ratelimiter.gateway.limiter.LimitPolicy;
import dev.ratelimiter.gateway.limiter.RateLimiter;
import dev.ratelimiter.gateway.limiter.RedisGuard;
import dev.ratelimiter.gateway.limiter.Tier;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.timelimiter.TimeLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

/** Filter behaviour with a fake limiter: identity, policy wiring, headers, 429 shape. */
class RateLimitGatewayFilterFactoryTest {

    private final FakeLimiter limiter = new FakeLimiter();
    private final GatewayFilter filter = filter(limiter, null);
    private final AtomicBoolean forwarded = new AtomicBoolean();
    private final GatewayFilterChain chain = exchange -> {
        forwarded.set(true);
        return Mono.empty();
    };

    @Test
    void missingApiKeyIs401AndNotForwarded() {
        MockServerWebExchange exchange = exchange(null);

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("unauthorized");
        assertThat(forwarded).isFalse();
        assertThat(limiter.lastPolicy.get()).as("limiter must not be called").isNull();
    }

    @Test
    void unknownApiKeyIs401() {
        MockServerWebExchange exchange = exchange("bogus");

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(forwarded).isFalse();
    }

    @Test
    void allowedRequestIsForwardedWithRateLimitHeaders() {
        limiter.next = new Decision(true, 100, 99, 1, 0);
        MockServerWebExchange exchange = exchange("free-key");

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        assertThat(forwarded).isTrue();
        assertThat(exchange.getResponse().getHeaders().getFirst("RateLimit-Remaining")).isEqualTo("99");
        assertThat(limiter.lastClientId.get()).isEqualTo("key:alice");
        assertThat(limiter.lastRouteId.get()).isEqualTo("orders");
        assertThat(limiter.lastPolicy.get()).isEqualTo(new LimitPolicy(Algorithm.TOKEN_BUCKET, 100, Duration.ofMinutes(1)));
    }

    @Test
    void rejectedRequestIs429WithRetryAfterAndJsonBody() {
        limiter.next = new Decision(false, 100, 0, 60, 3);
        MockServerWebExchange exchange = exchange("free-key");

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        assertThat(forwarded).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(exchange.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo("3");
        assertThat(exchange.getResponse().getHeaders().getFirst("RateLimit-Remaining")).isEqualTo("0");
        assertThat(exchange.getResponse().getBodyAsString().block())
                .isEqualTo("{\"error\":\"rate_limited\",\"message\":\"Rate limit exceeded\",\"retryAfterSeconds\":3}");
    }

    // --- Redis unavailable: the route's failure mode decides ---

    @Test
    void failOpenForwardsWithoutRateLimitHeadersAndSaysSo() {
        limiter.failWith = new IllegalStateException("redis down");
        MockServerWebExchange exchange = exchange("free-key");

        StepVerifier.create(filter(limiter, FailureMode.FAIL_OPEN).filter(exchange, chain)).verifyComplete();

        assertThat(forwarded).isTrue();
        assertThat(exchange.getResponse().getHeaders().getFirst(RateLimitGatewayFilterFactory.FALLBACK_HEADER))
                .isEqualTo("FAIL_OPEN");
        assertThat(exchange.getResponse().getHeaders().containsKey("RateLimit-Limit")).isFalse();
    }

    @Test
    void failClosedIs503WithRetryAfterAndIsNotForwarded() {
        limiter.failWith = new IllegalStateException("redis down");
        MockServerWebExchange exchange = exchange("free-key");

        StepVerifier.create(filter(limiter, FailureMode.FAIL_CLOSED).filter(exchange, chain)).verifyComplete();

        assertThat(forwarded).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(exchange.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo("5");
        assertThat(exchange.getResponse().getHeaders().getFirst(RateLimitGatewayFilterFactory.FALLBACK_HEADER))
                .isEqualTo("FAIL_CLOSED");
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("rate_limiter_unavailable");
    }

    @Test
    void localFallbackReportsThisInstancesShareOfTheLimit() {
        limiter.failWith = new IllegalStateException("redis down");
        MockServerWebExchange exchange = exchange("free-key");

        StepVerifier.create(filter(limiter, FailureMode.LOCAL_FALLBACK).filter(exchange, chain)).verifyComplete();

        assertThat(forwarded).isTrue();
        assertThat(exchange.getResponse().getHeaders().getFirst(RateLimitGatewayFilterFactory.FALLBACK_HEADER))
                .isEqualTo("LOCAL_FALLBACK");
        // FREE is 100/min across FALLBACK_INSTANCES = 4.
        assertThat(exchange.getResponse().getHeaders().getFirst("RateLimit-Limit")).isEqualTo("25");
        assertThat(exchange.getResponse().getHeaders().getFirst("RateLimit-Remaining")).isEqualTo("24");
    }

    @Test
    void redisDecisionCarriesNoFallbackHeader() {
        MockServerWebExchange exchange = exchange("free-key");

        StepVerifier.create(filter(limiter, FailureMode.FAIL_CLOSED).filter(exchange, chain)).verifyComplete();

        assertThat(exchange.getResponse().getHeaders().containsKey(RateLimitGatewayFilterFactory.FALLBACK_HEADER)).isFalse();
    }

    private static MockServerWebExchange exchange(String apiKey) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get("/orders/1");
        if (apiKey != null) {
            request.header(CallerResolver.API_KEY_HEADER, apiKey);
        }
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        exchange.getAttributes().put(GATEWAY_ROUTE_ATTR,
                Route.async().id("orders").uri("http://upstream").predicate(e -> true).build());
        return exchange;
    }

    private static final int FALLBACK_INSTANCES = 4;

    /** @param failureMode for route "orders"; null means the default */
    private static GatewayFilter filter(RateLimiter limiter, FailureMode failureMode) {
        var properties = new RateLimiterProperties(
                Map.of("free-key", new Client("alice", Tier.FREE)),
                Map.of(Tier.ANONYMOUS, new Limit(20, Duration.ofMinutes(1)),
                        Tier.FREE, new Limit(100, Duration.ofMinutes(1)),
                        Tier.PAID, new Limit(1000, Duration.ofMinutes(1))),
                Map.of("orders", new RoutePolicy(null, null, null, failureMode)),
                0);
        PolicyResolver policies = new PolicyResolver(properties);
        // Retry-After on FAIL_CLOSED is the breaker's open-state wait: 5 s here.
        CircuitBreaker breaker = CircuitBreaker.of("redis",
                CircuitBreakerConfig.custom().waitDurationInOpenState(Duration.ofSeconds(5)).build());
        RedisGuard guard = new RedisGuard(breaker,
                TimeLimiter.of(Duration.ofSeconds(1)), new LocalFallbackLimiter(FALLBACK_INSTANCES));
        return new RateLimitGatewayFilterFactory(policies, new CallerResolver(policies, properties), guard,
                List.of(limiter)).apply(new Object());
    }

    private static final class FakeLimiter implements RateLimiter {
        Decision next = new Decision(true, 1, 0, 0, 0);
        RuntimeException failWith;
        final AtomicReference<String> lastRouteId = new AtomicReference<>();
        final AtomicReference<String> lastClientId = new AtomicReference<>();
        final AtomicReference<LimitPolicy> lastPolicy = new AtomicReference<>();

        @Override
        public Algorithm algorithm() {
            return Algorithm.TOKEN_BUCKET;
        }

        @Override
        public Mono<Decision> tryAcquire(String routeId, String clientId, LimitPolicy policy) {
            lastRouteId.set(routeId);
            lastClientId.set(clientId);
            lastPolicy.set(policy);
            return failWith != null ? Mono.error(failWith) : Mono.just(next);
        }
    }
}
