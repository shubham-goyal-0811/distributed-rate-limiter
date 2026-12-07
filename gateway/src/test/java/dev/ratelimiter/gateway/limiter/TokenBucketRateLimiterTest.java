package dev.ratelimiter.gateway.limiter;

import dev.ratelimiter.gateway.IntegrationTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract tests for scripts/token_bucket.lua against real Redis.
 *
 * <p>Redis time can't be faked, so refill tests sleep. Rates are chosen so that one token takes
 * much longer than a Redis round trip, and assertions carry explicit tolerance where timing matters.
 */
class TokenBucketRateLimiterTest extends IntegrationTestSupport {

    private static final String ROUTE = "orders";

    @Autowired
    TokenBucketRateLimiter limiter;

    @Test
    void freshBucketStartsFull() {
        Decision d = acquire(client(), policy(10, Duration.ofMinutes(1)));

        assertThat(d.allowed()).isTrue();
        assertThat(d.remaining()).isEqualTo(9);
        assertThat(d.retryAfterSeconds()).isZero();
        assertThat(d.limit()).isEqualTo(10);
    }

    @Test
    void allowsExactlyCapacityThenRejects() {
        String client = client();
        LimitPolicy policy = policy(5, Duration.ofHours(1)); // refill negligible during the test

        for (int i = 0; i < 5; i++) {
            Decision d = acquire(client, policy);
            assertThat(d.allowed()).as("request %d", i + 1).isTrue();
            assertThat(d.remaining()).isEqualTo(4 - i);
        }
        Decision rejected = acquire(client, policy);

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.remaining()).isZero();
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

        int allowed = countAllowedUntilRejected(client, policy);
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
    void bucketKeyFollowsNamingSchemeAndHasTtl() {
        String client = client();
        acquire(client, policy(10, Duration.ofSeconds(10)));

        String key = "rl:{" + ROUTE + ":" + client + "}:tb";
        Long pttl = redis.execute(c -> c.keyCommands().pTtl(ByteBuffer.wrap(key.getBytes(StandardCharsets.UTF_8))))
                .next().block();

        assertThat(redis.hasKey(key).block()).isTrue();
        // Expired bucket == full bucket, so the TTL never needs to exceed the time to refill from empty.
        assertThat(pttl).isPositive().isLessThanOrEqualTo(10_000);
    }

    @Test
    void idleBucketExpires() throws InterruptedException {
        String client = client();
        acquire(client, policy(2, Duration.ofMillis(500)));

        Thread.sleep(1_000);

        assertThat(redis.hasKey("rl:{" + ROUTE + ":" + client + "}:tb").block()).isFalse();
    }

    @Test
    void bucketsAreIsolatedPerClientAndPerRoute() {
        String alice = client();
        String bob = client();
        LimitPolicy policy = policy(1, Duration.ofHours(1));
        acquire(alice, policy);

        assertThat(acquire(alice, policy).allowed()).isFalse();
        assertThat(acquire(bob, policy).allowed()).as("other client").isTrue();
        assertThat(limiter.tryAcquire("search", alice, policy).block().allowed()).as("other route").isTrue();
    }

    private Decision acquire(String client, LimitPolicy policy) {
        return limiter.tryAcquire(ROUTE, client, policy).block();
    }

    private void drain(String client, LimitPolicy policy, int n) {
        for (int i = 0; i < n; i++) {
            assertThat(acquire(client, policy).allowed()).as("drain %d", i + 1).isTrue();
        }
    }

    private int countAllowedUntilRejected(String client, LimitPolicy policy) {
        int allowed = 0;
        while (acquire(client, policy).allowed()) {
            allowed++;
            assertThat(allowed).as("runaway refill").isLessThan(1_000);
        }
        return allowed;
    }

    private static LimitPolicy policy(long limit, Duration period) {
        return new LimitPolicy(Algorithm.TOKEN_BUCKET, limit, period);
    }

    private static String client() {
        return "c-" + UUID.randomUUID();
    }
}
