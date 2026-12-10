package dev.ratelimiter.gateway.limiter;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import io.github.resilience4j.reactor.timelimiter.TimeLimiterOperator;
import io.github.resilience4j.timelimiter.TimeLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Runs a Redis rate check under a strict timeout and a circuit breaker, and answers with the
 * route's {@link FailureMode} when Redis can't.
 *
 * <pre>
 *   check ── TimeLimiter (e.g. 20 ms) ── CircuitBreaker ──▶ Redis decision
 *                                              │ error, timeout, or breaker open
 *                                              ▼
 *                               FAIL_OPEN | FAIL_CLOSED | LOCAL_FALLBACK
 * </pre>
 *
 * The timeout is inside the breaker, so timeouts count as failures. Once enough calls fail, the
 * breaker opens and later checks skip Redis entirely: during an outage requests get the fallback
 * at once, instead of each waiting out the timeout. After a wait it lets a few trial calls
 * through (half-open) and closes again if they succeed.
 *
 * <p>A timed-out check may still run in Redis after we stopped waiting, consuming quota that the
 * caller never used. That errs toward rejecting more, never toward admitting more.
 */
public class RedisGuard {

    private static final Logger log = LoggerFactory.getLogger(RedisGuard.class);

    private final CircuitBreaker breaker;
    private final TimeLimiter timeLimiter;
    private final LocalFallbackLimiter local;
    private final long failClosedRetryAfterSeconds;

    public RedisGuard(CircuitBreaker breaker, TimeLimiter timeLimiter, LocalFallbackLimiter local) {
        this.breaker = breaker;
        this.timeLimiter = timeLimiter;
        this.local = local;
        // Tell rejected callers to come back when the breaker will next try Redis.
        long waitMillis = breaker.getCircuitBreakerConfig().getWaitIntervalFunctionInOpenState().apply(1);
        this.failClosedRetryAfterSeconds = Math.max(1, (waitMillis + 999) / 1000);
        breaker.getEventPublisher().onStateTransition(event ->
                log.warn("Redis circuit breaker {}", event.getStateTransition()));
    }

    public Mono<Decision> tryAcquire(RateLimiter limiter, String routeId, String callerId,
                                     LimitPolicy policy, FailureMode mode) {
        return Mono.defer(() -> limiter.tryAcquire(routeId, callerId, policy))
                .transformDeferred(TimeLimiterOperator.of(timeLimiter))
                .transformDeferred(CircuitBreakerOperator.of(breaker))
                .onErrorResume(error -> {
                    // Debug, not warn: during an outage this fires on every request. Outages are
                    // logged once per breaker state change instead.
                    log.debug("Rate check on {} failed ({}), using {}", routeId, error.toString(), mode);
                    return Mono.just(fallback(mode, routeId, callerId, policy));
                });
    }

    public CircuitBreaker.State breakerState() {
        return breaker.getState();
    }

    private Decision fallback(FailureMode mode, String routeId, String callerId, LimitPolicy policy) {
        return switch (mode) {
            case FAIL_OPEN -> new Decision(true, policy.limit(), policy.limit(), 0, 0, FailureMode.FAIL_OPEN);
            case FAIL_CLOSED -> new Decision(false, policy.limit(), 0,
                    failClosedRetryAfterSeconds, failClosedRetryAfterSeconds, FailureMode.FAIL_CLOSED);
            case LOCAL_FALLBACK -> local.tryAcquire(routeId, callerId, policy);
        };
    }
}
