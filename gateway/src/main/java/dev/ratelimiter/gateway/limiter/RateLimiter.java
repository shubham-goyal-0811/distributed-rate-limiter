package dev.ratelimiter.gateway.limiter;

import reactor.core.publisher.Mono;

/** One rate-limiting algorithm. Each check-and-consume must be atomic across all gateway instances. */
public interface RateLimiter {

    Algorithm algorithm();

    Mono<Decision> tryAcquire(String routeId, String clientId, LimitPolicy policy);
}
