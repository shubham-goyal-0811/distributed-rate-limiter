package dev.ratelimiter.gateway.limiter;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Token bucket specifics: continuous refill, capped at capacity. Rates are chosen so one token
 * takes much longer than a Redis round trip, with explicit tolerance where timing matters.
 */
class TokenBucketRateLimiterTest extends LimiterContractTest {

    @Autowired
    TokenBucketRateLimiter limiter;

    @Override
    LuaScriptRateLimiter limiter() {
        return limiter;
    }

    @Override
    String keySuffix() {
        return "tb";
    }

    @Test
    void retryAfterIsTimeUntilNextToken() {
        String client = client();
        LimitPolicy policy = policy(5, Duration.ofSeconds(50)); // 0.1 token/s -> 10 s per token
        drain(client, policy, 5);

        Decision rejected = acquire(client, policy);

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterSeconds()).isBetween(9L, 10L);
    }

    @Test
    void rejectedRequestsDoNotConsumeTokens() throws InterruptedException {
        String client = client();
        LimitPolicy policy = policy(2, Duration.ofSeconds(2)); // 1 token/s
        drain(client, policy, 2);
        for (int i = 0; i < 20; i++) {
            assertThat(acquire(client, policy).allowed()).isFalse();
        }

        Thread.sleep(1_100);

        // If rejections had driven the balance negative, this would still be rejected.
        assertThat(acquire(client, policy).allowed()).isTrue();
    }

    @Test
    void refillsContinuouslyOverTime() throws InterruptedException {
        String client = client();
        LimitPolicy policy = policy(10, Duration.ofSeconds(2)); // 5 tokens/s -> 200 ms per token
        drain(client, policy, 10);

        Thread.sleep(500); // ~2.5 tokens

        int allowed = 0;
        while (acquire(client, policy).allowed()) {
            allowed++;
            assertThat(allowed).as("runaway refill").isLessThan(1_000);
        }
        assertThat(allowed).isBetween(2, 4); // upper slack for slow CI round trips
    }

    @Test
    void neverRefillsBeyondCapacity() throws InterruptedException {
        String client = client();
        LimitPolicy policy = policy(3, Duration.ofMillis(600)); // full again after 600 ms
        acquire(client, policy);

        Thread.sleep(1_500); // long enough to "earn" ~7 tokens if uncapped

        assertThat(acquire(client, policy).remaining()).isEqualTo(2);
    }

    @Test
    void resetIsTimeUntilBucketIsFull() {
        String client = client();
        LimitPolicy policy = policy(10, Duration.ofSeconds(10)); // 1 token/s

        assertThat(acquire(client, policy).resetSeconds()).as("one token missing").isEqualTo(1);

        drain(client, policy, 9);
        Decision empty = acquire(client, policy);
        assertThat(empty.allowed()).isFalse();
        assertThat(empty.resetSeconds()).as("ten tokens missing").isBetween(9L, 10L);
    }

    @Test
    void ttlIsTimeUntilFull() {
        String client = client();
        acquire(client, policy(10, Duration.ofSeconds(10))); // one token missing -> full in 1 s

        // Expired bucket == full bucket, so the key needs to live only until it would be full.
        assertThat(pttl(key(client))).isPositive().isLessThanOrEqualTo(1_000);
    }
}
