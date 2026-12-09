package dev.ratelimiter.gateway.limiter;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** Fixed window specifics: the count resets at epoch-aligned window boundaries. */
class FixedWindowRateLimiterTest extends LimiterContractTest {

    @Autowired
    FixedWindowRateLimiter limiter;

    @Override
    LuaScriptRateLimiter limiter() {
        return limiter;
    }

    @Override
    String keySuffix() {
        return "fw";
    }

    @Test
    void countResetsAtTheWindowBoundary() throws InterruptedException {
        String client = client();
        LimitPolicy policy = policy(3, Duration.ofSeconds(1));
        sleepUntilWindowOffset(1_000, 100);
        drain(client, policy, 3);
        assertThat(acquire(client, policy).allowed()).isFalse();

        sleepUntilWindowOffset(1_000, 100); // same offset in the next window

        Decision d = acquire(client, policy);
        assertThat(d.allowed()).isTrue();
        assertThat(d.remaining()).isEqualTo(2);
    }

    @Test
    void retryAfterAndResetPointToTheEndOfTheWindow() {
        String client = client();
        LimitPolicy policy = policy(1, Duration.ofSeconds(10));
        long leftMs = 10_000 - redisTimeMs() % 10_000;
        long expected = (leftMs + 999) / 1000;
        acquire(client, policy);

        Decision rejected = acquire(client, policy);

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterSeconds()).isBetween(Math.max(1, expected - 1), expected);
        assertThat(rejected.resetSeconds()).isBetween(Math.max(1, expected - 1), expected);
    }

    @Test
    void keyExpiresWhenTheWindowEnds() {
        String client = client();
        long leftMs = 10_000 - redisTimeMs() % 10_000;
        acquire(client, policy(5, Duration.ofSeconds(10)));

        assertThat(pttl(key(client))).isPositive().isLessThanOrEqualTo(leftMs);
    }

    /**
     * The known weakness, pinned down so it is documented rather than surprising: a client can
     * spend a full window's limit just before the boundary and another just after it.
     */
    @Test
    void allowsTwiceTheLimitAcrossABoundary() throws InterruptedException {
        String client = client();
        LimitPolicy policy = policy(5, Duration.ofSeconds(2));
        sleepUntilWindowOffset(2_000, 1_500);
        int beforeBoundary = countAllowed(client, policy, 6);

        sleepUntilWindowOffset(2_000, 100); // ~600 ms later, in the next window
        int afterBoundary = countAllowed(client, policy, 6);

        assertThat(beforeBoundary).isEqualTo(5);
        assertThat(afterBoundary).isEqualTo(5);
    }
}
