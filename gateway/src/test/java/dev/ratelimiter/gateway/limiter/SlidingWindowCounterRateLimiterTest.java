package dev.ratelimiter.gateway.limiter;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sliding window counter specifics. Windows are 2 s with limit 5, and each test first aligns
 * itself inside a window using Redis' clock, so the previous window's weight is known:
 * weight = (2000 - ms into current window) / 2000.
 */
class SlidingWindowCounterRateLimiterTest extends LimiterContractTest {

    private static final long PERIOD_MS = 2_000;

    @Autowired
    SlidingWindowCounterRateLimiter limiter;

    @Override
    LuaScriptRateLimiter limiter() {
        return limiter;
    }

    @Override
    String keySuffix() {
        return "swc";
    }

    @Test
    void previousWindowStillCountsJustAfterTheBoundary() throws InterruptedException {
        String client = client();
        LimitPolicy policy = policy(5, Duration.ofMillis(PERIOD_MS));
        sleepUntilWindowOffset(PERIOD_MS, 1_500);
        assertThat(countAllowed(client, policy, 6)).isEqualTo(5);

        sleepUntilWindowOffset(PERIOD_MS, 100); // weight 0.95: estimate 4.75, no room for 1 more

        Decision rejected = acquire(client, policy);
        assertThat(rejected.allowed()).as("no 2x burst like fixed window").isFalse();
        assertThat(rejected.remaining()).isZero();
        // Room for 1 appears when 5 * weight <= 4, i.e. at offset 400: ~300 ms away.
        assertThat(rejected.retryAfterSeconds()).isEqualTo(1);

        Thread.sleep(400);
        assertThat(acquire(client, policy).allowed()).as("retry-after was accurate").isTrue();
    }

    @Test
    void previousWindowFadesOutAcrossTheCurrentWindow() throws InterruptedException {
        String client = client();
        LimitPolicy policy = policy(5, Duration.ofMillis(PERIOD_MS));
        sleepUntilWindowOffset(PERIOD_MS, 1_500);
        drain(client, policy, 5);

        sleepUntilWindowOffset(PERIOD_MS, 1_100); // next window, weight 0.45: estimate 2.25

        // 2.25 + 1 + 1 <= 5, but 2.25 + 2 + 1 > 5. Slack of one for a slow round trip
        // that lands past offset 1200 (weight 0.4, estimate 2.0).
        assertThat(countAllowed(client, policy, 5)).isBetween(2, 3);
    }

    /**
     * The approximation, pinned down. Five requests at the very end of one window are all still
     * inside the true rolling window 1.1 s later (the sliding log would admit 0), but the counter
     * assumes they were spread evenly and counts only half of them.
     */
    @Test
    void overAdmitsWhenThePreviousWindowWasBunchedAtItsEnd() throws InterruptedException {
        String client = client();
        LimitPolicy policy = policy(5, Duration.ofMillis(PERIOD_MS));
        sleepUntilWindowOffset(PERIOD_MS, 1_850);
        drain(client, policy, 5);

        sleepUntilWindowOffset(PERIOD_MS, 1_000); // weight 0.5: estimate 2.5

        assertThat(countAllowed(client, policy, 5)).isBetween(2, 3);
    }

    @Test
    void keyLivesUntilTheEndOfTheNextWindow() {
        String client = client();
        long leftMs = 10_000 - redisTimeMs() % 10_000;
        acquire(client, policy(5, Duration.ofSeconds(10)));

        assertThat(pttl(key(client))).isGreaterThan(10_000).isLessThanOrEqualTo(leftMs + 10_000);
    }
}
