package dev.ratelimiter.gateway.limiter;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.timelimiter.TimeLimiter;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** Timeout, circuit breaker and failure modes around a fake Redis limiter. */
class RedisGuardTest {

    private static final LimitPolicy POLICY = new LimitPolicy(Algorithm.TOKEN_BUCKET, 8, Duration.ofMinutes(1));
    private static final Decision FROM_REDIS = new Decision(true, 8, 7, 8, 0);
    private static final Duration TIMEOUT = Duration.ofMillis(50);
    private static final Duration OPEN_WAIT = Duration.ofMillis(300);

    private final FakeRedis redis = new FakeRedis();
    private final CircuitBreaker breaker = CircuitBreaker.of("redis", CircuitBreakerConfig.custom()
            .slidingWindowSize(4)
            .minimumNumberOfCalls(4)
            .failureRateThreshold(50)
            .waitDurationInOpenState(OPEN_WAIT)
            .permittedNumberOfCallsInHalfOpenState(2)
            .build());
    // 2 instances: LOCAL_FALLBACK allows 8 / 2 = 4 per caller on this instance.
    private final RedisGuard guard = new RedisGuard(breaker, TimeLimiter.of(TIMEOUT), new LocalFallbackLimiter(2));

    @Test
    void healthyRedisDecidesAndNoFallbackIsUsed() {
        assertThat(check(FailureMode.FAIL_CLOSED)).isEqualTo(FROM_REDIS);
    }

    @Test
    void eachFailureModeAnswersWhenRedisErrors() {
        redis.behaviour = () -> Mono.error(new IllegalStateException("connection refused"));

        assertThat(check(FailureMode.FAIL_OPEN)).isEqualTo(new Decision(true, 8, 8, 0, 0, FailureMode.FAIL_OPEN));
        assertThat(check(FailureMode.FAIL_CLOSED))
                .as("Retry-After = time until the breaker next tries Redis, rounded up")
                .isEqualTo(new Decision(false, 8, 0, 1, 1, FailureMode.FAIL_CLOSED));
        assertThat(check(FailureMode.LOCAL_FALLBACK)).isEqualTo(new Decision(true, 4, 3, 15, 0, FailureMode.LOCAL_FALLBACK));
    }

    @Test
    void slowRedisTimesOutAndTheFallbackAnswersWithinTheTimeout() {
        redis.behaviour = Mono::never;

        long started = System.nanoTime();
        Decision decision = check(FailureMode.FAIL_OPEN);
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(decision.fallback()).isEqualTo(FailureMode.FAIL_OPEN);
        assertThat(took).isGreaterThanOrEqualTo(TIMEOUT).isLessThan(Duration.ofMillis(500));
    }

    @Test
    void limiterThatThrowsInsteadOfReturningAnErrorStillFallsBack() {
        redis.behaviour = () -> {
            throw new IllegalStateException("thrown while building the call");
        };

        assertThat(check(FailureMode.FAIL_OPEN).fallback()).isEqualTo(FailureMode.FAIL_OPEN);
    }

    @Test
    void localFallbackEnforcesThisInstancesShare() {
        redis.behaviour = () -> Mono.error(new IllegalStateException("down"));

        long allowed = java.util.stream.IntStream.range(0, 10)
                .filter(i -> check(FailureMode.LOCAL_FALLBACK).allowed()).count();

        assertThat(allowed).isEqualTo(4);
    }

    @Test
    void breakerOpensAfterRepeatedFailuresThenSkipsRedis() {
        redis.behaviour = () -> Mono.error(new IllegalStateException("down"));
        for (int i = 0; i < 4; i++) {
            check(FailureMode.FAIL_OPEN);
        }
        assertThat(guard.breakerState()).isEqualTo(CircuitBreaker.State.OPEN);
        int callsWhenOpened = redis.calls.get();

        Decision decision = check(FailureMode.FAIL_OPEN);

        assertThat(decision.fallback()).isEqualTo(FailureMode.FAIL_OPEN);
        assertThat(redis.calls.get()).as("open breaker does not call Redis").isEqualTo(callsWhenOpened);
    }

    @Test
    void timeoutsCountAsFailuresAndOpenTheBreaker() {
        redis.behaviour = Mono::never;
        for (int i = 0; i < 4; i++) {
            check(FailureMode.FAIL_OPEN);
        }

        assertThat(guard.breakerState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    void breakerHalfOpensAfterTheWaitAndClosesWhenRedisIsBack() throws InterruptedException {
        redis.behaviour = () -> Mono.error(new IllegalStateException("down"));
        for (int i = 0; i < 4; i++) {
            check(FailureMode.FAIL_OPEN);
        }
        assertThat(guard.breakerState()).isEqualTo(CircuitBreaker.State.OPEN);

        redis.behaviour = () -> Mono.just(FROM_REDIS);
        Thread.sleep(OPEN_WAIT.plusMillis(100).toMillis());

        assertThat(check(FailureMode.FAIL_OPEN)).as("trial call goes to Redis").isEqualTo(FROM_REDIS);
        assertThat(guard.breakerState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        assertThat(check(FailureMode.FAIL_OPEN)).isEqualTo(FROM_REDIS);
        assertThat(guard.breakerState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void failedTrialCallReopensTheBreaker() throws InterruptedException {
        redis.behaviour = () -> Mono.error(new IllegalStateException("down"));
        for (int i = 0; i < 4; i++) {
            check(FailureMode.FAIL_OPEN);
        }
        Thread.sleep(OPEN_WAIT.plusMillis(100).toMillis());

        check(FailureMode.FAIL_OPEN);
        check(FailureMode.FAIL_OPEN);

        assertThat(guard.breakerState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    private Decision check(FailureMode mode) {
        return guard.tryAcquire(redis, "r", "k", POLICY, mode).block(Duration.ofSeconds(2));
    }

    private static final class FakeRedis implements RateLimiter {
        final AtomicInteger calls = new AtomicInteger();
        volatile Supplier<Mono<Decision>> behaviour = () -> Mono.just(FROM_REDIS);

        @Override
        public Algorithm algorithm() {
            return Algorithm.TOKEN_BUCKET;
        }

        @Override
        public Mono<Decision> tryAcquire(String routeId, String clientId, LimitPolicy policy) {
            calls.incrementAndGet();
            return behaviour.get();
        }
    }
}
