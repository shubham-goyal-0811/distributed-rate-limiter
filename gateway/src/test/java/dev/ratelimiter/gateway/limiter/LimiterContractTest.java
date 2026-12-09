package dev.ratelimiter.gateway.limiter;

import dev.ratelimiter.gateway.IntegrationTestSupport;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Behaviour every algorithm must share, run against real Redis. Each algorithm's test class
 * extends this and adds the behaviour that makes it different (refill, windows, boundaries).
 *
 * <p>Redis time can't be faked, so timing tests sleep, and window tests first align themselves
 * to a window boundary using Redis' own clock ({@link #sleepUntilWindowOffset}).
 */
abstract class LimiterContractTest extends IntegrationTestSupport {

    static final String ROUTE = "orders";

    abstract LuaScriptRateLimiter limiter();

    abstract String keySuffix();

    @Test
    void freshCallerHasTheFullLimit() {
        Decision d = acquire(client(), policy(10, Duration.ofHours(1)));

        assertThat(d.allowed()).isTrue();
        assertThat(d.limit()).isEqualTo(10);
        assertThat(d.remaining()).isEqualTo(9);
        assertThat(d.retryAfterSeconds()).isZero();
    }

    @Test
    void allowsExactlyTheLimitThenRejects() {
        String client = client();
        LimitPolicy policy = policy(5, Duration.ofHours(1));
        avoidWindowBoundary(policy);

        for (int i = 0; i < 5; i++) {
            Decision d = acquire(client, policy);
            assertThat(d.allowed()).as("request %d", i + 1).isTrue();
            assertThat(d.remaining()).as("remaining after request %d", i + 1).isEqualTo(4 - i);
        }
        Decision rejected = acquire(client, policy);

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.remaining()).isZero();
        assertThat(rejected.retryAfterSeconds()).isPositive();
        assertThat(rejected.resetSeconds()).isPositive();
    }

    @Test
    void keyFollowsTheNamingSchemeAndHasATtl() {
        String client = client();
        acquire(client, policy(10, Duration.ofSeconds(10)));

        String key = key(client);
        assertThat(redis.hasKey(key).block()).as(key).isTrue();
        // No algorithm needs state for longer than two periods (sliding counter's previous window).
        assertThat(pttl(key)).isPositive().isLessThanOrEqualTo(20_000);
    }

    @Test
    void idleStateExpires() throws InterruptedException {
        String client = client();
        acquire(client, policy(2, Duration.ofMillis(300)));

        Thread.sleep(900); // > 2 periods

        assertThat(redis.hasKey(key(client)).block()).isFalse();
    }

    @Test
    void limitsAreIsolatedPerClientAndPerRoute() {
        String alice = client();
        String bob = client();
        LimitPolicy policy = policy(1, Duration.ofHours(1));
        avoidWindowBoundary(policy);
        acquire(alice, policy);

        assertThat(acquire(alice, policy).allowed()).isFalse();
        assertThat(acquire(bob, policy).allowed()).as("other client").isTrue();
        assertThat(limiter().tryAcquire("search", alice, policy).block().allowed()).as("other route").isTrue();
    }

    // --- helpers -------------------------------------------------------------------------

    Decision acquire(String client, LimitPolicy policy) {
        return limiter().tryAcquire(ROUTE, client, policy).block();
    }

    int countAllowed(String client, LimitPolicy policy, int attempts) {
        int allowed = 0;
        for (int i = 0; i < attempts; i++) {
            if (acquire(client, policy).allowed()) {
                allowed++;
            }
        }
        return allowed;
    }

    void drain(String client, LimitPolicy policy, int n) {
        for (int i = 0; i < n; i++) {
            assertThat(acquire(client, policy).allowed()).as("drain %d", i + 1).isTrue();
        }
    }

    LimitPolicy policy(long limit, Duration period) {
        return new LimitPolicy(limiter().algorithm(), limit, period);
    }

    String key(String client) {
        return "rl:{" + ROUTE + ":" + client + "}:" + keySuffix();
    }

    long pttl(String key) {
        return redis.execute(c -> c.keyCommands().pTtl(ByteBuffer.wrap(key.getBytes(StandardCharsets.UTF_8))))
                .next().block();
    }

    long redisTimeMs() {
        return redis.execute(c -> c.serverCommands().time()).next().block();
    }

    /**
     * Sleeps until Redis' clock is {@code offsetMs} into a window of {@code periodMs}. Windows are
     * aligned to the Unix epoch, so this puts the test at a known position inside one.
     */
    void sleepUntilWindowOffset(long periodMs, long offsetMs) throws InterruptedException {
        long into = redisTimeMs() % periodMs;
        long wait = Math.floorMod(offsetMs - into, periodMs);
        if (wait < 20) {
            wait += periodMs; // too close to call: take the next window
        }
        Thread.sleep(wait);
    }

    /** For long-window tests: never start within 5 s of a window boundary. */
    void avoidWindowBoundary(LimitPolicy policy) {
        long period = policy.period().toMillis();
        long left = period - redisTimeMs() % period;
        if (left < 5_000) {
            try {
                Thread.sleep(left + 50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static String client() {
        return "c-" + UUID.randomUUID();
    }
}
