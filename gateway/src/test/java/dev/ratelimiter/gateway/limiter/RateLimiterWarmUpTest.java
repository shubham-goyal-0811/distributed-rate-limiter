package dev.ratelimiter.gateway.limiter;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** Startup warm-up of each limiter, against fake limiters (no Redis). */
class RateLimiterWarmUpTest {

    @Test
    void runsEachLimiterTheConfiguredNumberOfTimes() {
        FakeLimiter tokenBucket = new FakeLimiter(Algorithm.TOKEN_BUCKET, FakeLimiter::allowed);
        FakeLimiter fixedWindow = new FakeLimiter(Algorithm.FIXED_WINDOW, FakeLimiter::allowed);

        boolean done = new RateLimiterWarmUp(List.of(tokenBucket, fixedWindow), new LocalFallbackLimiter(1), 25).warmUp();

        assertThat(done).isTrue();
        assertThat(tokenBucket.calls).hasSize(25);
        assertThat(fixedWindow.calls).hasSize(25);
    }

    @Test
    void usesItsOwnRouteAndOneCallerPerStart() {
        FakeLimiter limiter = new FakeLimiter(Algorithm.SLIDING_WINDOW_LOG, FakeLimiter::allowed);

        new RateLimiterWarmUp(List.of(limiter), new LocalFallbackLimiter(1), 3).warmUp();

        assertThat(limiter.calls).allSatisfy(call -> {
            assertThat(call.routeId()).isEqualTo(RateLimiterWarmUp.ROUTE);
            assertThat(call.callerId()).startsWith("warm-up-");
            // A short period, so the keys expire almost at once.
            assertThat(call.policy().period()).isEqualTo(Duration.ofSeconds(1));
        });
        assertThat(limiter.calls).extracting(Call::callerId).containsOnly(limiter.calls.get(0).callerId());
    }

    @Test
    void aSlowFirstCheckIsWaitedForNotTimedOutLikeARealRequest() {
        // Far over the 20 ms request timeout, well under the warm-up's own.
        FakeLimiter slow = new FakeLimiter(Algorithm.TOKEN_BUCKET,
                () -> FakeLimiter.allowed().delayElement(Duration.ofMillis(200)));

        boolean done = new RateLimiterWarmUp(List.of(slow), new LocalFallbackLimiter(1), 2).warmUp();

        assertThat(done).isTrue();
        assertThat(slow.calls).hasSize(2);
    }

    @Test
    void stopsAtTheFirstFailureWithoutFailingStartup() {
        FakeLimiter failing = new FakeLimiter(Algorithm.TOKEN_BUCKET,
                () -> Mono.error(new IllegalStateException("Redis is down")));
        FakeLimiter next = new FakeLimiter(Algorithm.FIXED_WINDOW, FakeLimiter::allowed);

        boolean done = new RateLimiterWarmUp(List.of(failing, next), new LocalFallbackLimiter(1), 10).warmUp();

        assertThat(done).isFalse();
        assertThat(failing.calls).hasSize(1);
        assertThat(next.calls).isEmpty();
    }

    @Test
    void zeroChecksTurnsItOff() {
        FakeLimiter limiter = new FakeLimiter(Algorithm.TOKEN_BUCKET, FakeLimiter::allowed);

        boolean done = new RateLimiterWarmUp(List.of(limiter), new LocalFallbackLimiter(1), 0).warmUp();

        assertThat(done).isTrue();
        assertThat(limiter.calls).isEmpty();
    }

    private record Call(String routeId, String callerId, LimitPolicy policy) {
    }

    private static final class FakeLimiter implements RateLimiter {

        private final Algorithm algorithm;
        private final Supplier<Mono<Decision>> answer;
        private final List<Call> calls = new ArrayList<>();

        FakeLimiter(Algorithm algorithm, Supplier<Mono<Decision>> answer) {
            this.algorithm = algorithm;
            this.answer = answer;
        }

        static Mono<Decision> allowed() {
            return Mono.just(new Decision(true, 1_000_000, 999_999, 1, 0));
        }

        @Override
        public Algorithm algorithm() {
            return algorithm;
        }

        @Override
        public Mono<Decision> tryAcquire(String routeId, String clientId, LimitPolicy policy) {
            calls.add(new Call(routeId, clientId, policy));
            return answer.get();
        }
    }
}
