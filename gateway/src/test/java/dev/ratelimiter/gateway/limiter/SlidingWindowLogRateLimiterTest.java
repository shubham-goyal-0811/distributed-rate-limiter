package dev.ratelimiter.gateway.limiter;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** Sliding window log specifics: exact rolling window, no boundary burst. */
class SlidingWindowLogRateLimiterTest extends LimiterContractTest {

    @Autowired
    SlidingWindowLogRateLimiter limiter;

    @Override
    LuaScriptRateLimiter limiter() {
        return limiter;
    }

    @Override
    String keySuffix() {
        return "swl";
    }

    @Test
    void noBurstAcrossAWindowBoundary() throws InterruptedException {
        String client = client();
        LimitPolicy policy = policy(5, Duration.ofSeconds(2));
        sleepUntilWindowOffset(2_000, 1_500);
        int beforeBoundary = countAllowed(client, policy, 6);

        sleepUntilWindowOffset(2_000, 100); // ~600 ms later: all 5 are still inside the window
        int afterBoundary = countAllowed(client, policy, 6);

        assertThat(beforeBoundary).isEqualTo(5);
        assertThat(afterBoundary).isZero();
    }

    @Test
    void windowSlidesOneRequestAtATime() throws InterruptedException {
        String client = client();
        LimitPolicy policy = policy(2, Duration.ofMillis(1_500));
        acquire(client, policy);                       // A at t0
        Thread.sleep(700);
        acquire(client, policy);                       // B at t0 + 700
        Decision rejected = acquire(client, policy);   // C: window full

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterSeconds()).as("A leaves at t0 + 1500, ~800 ms away").isEqualTo(1);
        assertThat(rejected.resetSeconds()).as("B leaves at t0 + 2200").isBetween(1L, 2L);

        Thread.sleep(900); // t0 + ~1600: A has left, B has not

        assertThat(countAllowed(client, policy, 3)).isEqualTo(1);
    }

    @Test
    void rejectedRequestsAreNotLogged() throws InterruptedException {
        String client = client();
        LimitPolicy policy = policy(2, Duration.ofSeconds(1));
        drain(client, policy, 2);
        for (int i = 0; i < 10; i++) {
            assertThat(acquire(client, policy).allowed()).isFalse();
        }

        Thread.sleep(1_100);

        // If the rejections had been logged, the window would still be full.
        assertThat(countAllowed(client, policy, 3)).isEqualTo(2);
        assertThat(redis.opsForZSet().size(key(client)).block()).isEqualTo(2);
    }

    @Test
    void keyExpiresOnePeriodAfterTheNewestRequest() {
        String client = client();
        acquire(client, policy(5, Duration.ofSeconds(10)));

        assertThat(pttl(key(client))).isPositive().isLessThanOrEqualTo(10_000);
    }
}
