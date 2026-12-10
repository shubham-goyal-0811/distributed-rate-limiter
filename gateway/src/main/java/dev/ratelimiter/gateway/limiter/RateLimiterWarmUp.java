package dev.ratelimiter.gateway.limiter;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.timelimiter.TimeLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Runs every rate limiter a number of times at startup, before the instance reports ready.
 *
 * <p>The first rate check in a fresh JVM is slow: classes load, Lettuce and Reactor set up their
 * code paths, and the first EVALSHA of a script on a fresh Redis needs a second round trip
 * (NOSCRIPT, then EVAL). That first check can easily exceed the 20 ms Redis timeout. A real
 * request would then get its route's failure mode: a 503 on a {@code FAIL_CLOSED} route, or an
 * uncounted request on a {@code FAIL_OPEN} one. Spring Boot runs {@link ApplicationRunner}s
 * before it marks the instance ready, so with this warm-up the load balancer only sends traffic
 * once those slow first checks are done.
 *
 * <p>Checks run through a throwaway {@link RedisGuard} with a generous timeout and its own
 * breaker. That exercises the same code path as real requests, but a slow warm-up can't time
 * out or count toward opening the real breaker. Keys use a route id no real route has, a caller
 * id unique to this start, and a one-second period, so they expire almost at once.
 *
 * <p>If Redis can't answer, warm-up stops at the first failure and the instance starts anyway:
 * an instance whose Redis is down should still serve requests through its failure modes.
 */
public class RateLimiterWarmUp implements ApplicationRunner {

    static final String ROUTE = "warm-up";
    static final Duration CHECK_TIMEOUT = Duration.ofSeconds(2);

    private static final Logger log = LoggerFactory.getLogger(RateLimiterWarmUp.class);

    private final List<RateLimiter> limiters;
    private final RedisGuard guard;
    private final int checksPerLimiter;

    public RateLimiterWarmUp(List<RateLimiter> limiters, LocalFallbackLimiter local, int checksPerLimiter) {
        this.limiters = List.copyOf(limiters);
        this.guard = new RedisGuard(CircuitBreaker.ofDefaults("redis-warm-up"), TimeLimiter.of(CHECK_TIMEOUT), local);
        this.checksPerLimiter = checksPerLimiter;
    }

    @Override
    public void run(ApplicationArguments args) {
        warmUp();
    }

    /** Returns true if every check of every limiter was answered by Redis. */
    boolean warmUp() {
        if (checksPerLimiter <= 0) {
            return true;
        }
        String caller = "warm-up-" + UUID.randomUUID();
        long started = System.nanoTime();
        for (RateLimiter limiter : limiters) {
            LimitPolicy policy = new LimitPolicy(limiter.algorithm(), 1_000_000, Duration.ofSeconds(1));
            long firstMicros = 0;
            long slowestAfterFirstMicros = 0;
            for (int i = 0; i < checksPerLimiter; i++) {
                long checkStarted = System.nanoTime();
                // FAIL_CLOSED: a check Redis didn't answer comes back as a fallback decision.
                Decision decision = guard.tryAcquire(limiter, ROUTE, caller, policy, FailureMode.FAIL_CLOSED)
                        .block(CHECK_TIMEOUT.multipliedBy(2));
                long micros = (System.nanoTime() - checkStarted) / 1_000;
                if (decision == null || decision.fallback() != null) {
                    log.warn("Rate limiter warm-up stopped: Redis did not answer a {} check. "
                            + "Starting anyway; first requests may get their route's failure mode.",
                            limiter.algorithm());
                    return false;
                }
                if (i == 0) {
                    firstMicros = micros;
                } else {
                    slowestAfterFirstMicros = Math.max(slowestAfterFirstMicros, micros);
                }
            }
            log.info("Warmed up {}: first check {} ms, slowest of the next {} {} ms",
                    limiter.algorithm(), millis(firstMicros), checksPerLimiter - 1, millis(slowestAfterFirstMicros));
        }
        log.info("Rate limiter warm-up done: {} checks in {} ms",
                checksPerLimiter * limiters.size(), (System.nanoTime() - started) / 1_000_000);
        return true;
    }

    private static String millis(long micros) {
        return String.format("%.1f", micros / 1000.0);
    }
}
