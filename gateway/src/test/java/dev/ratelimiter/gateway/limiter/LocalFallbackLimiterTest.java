package dev.ratelimiter.gateway.limiter;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalFallbackLimiterTest {

    private static final LimitPolicy HUNDRED_PER_MINUTE = new LimitPolicy(Algorithm.TOKEN_BUCKET, 100, Duration.ofMinutes(1));

    private final AtomicLong now = new AtomicLong(0);

    @Test
    void eachInstanceGetsItsShareOfTheLimit() {
        LocalFallbackLimiter limiter = limiter(4, 100);

        assertThat(admitted(limiter, "k", HUNDRED_PER_MINUTE, 40)).isEqualTo(25);
    }

    @Test
    void shareIsAtLeastOneSoASmallLimitNeverBlocksEveryone() {
        LocalFallbackLimiter limiter = limiter(4, 100);

        assertThat(limiter.localLimit(3)).isEqualTo(1);
        assertThat(limiter.localLimit(100)).isEqualTo(25);
        assertThat(limiter.localLimit(101)).isEqualTo(25);
    }

    @Test
    void decisionIsMarkedAsLocalFallbackWithItsOwnLimit() {
        Decision decision = limiter(4, 100).tryAcquire("r", "k", HUNDRED_PER_MINUTE);

        assertThat(decision).isEqualTo(new Decision(true, 25, 24, 3, 0, FailureMode.LOCAL_FALLBACK));
    }

    @Test
    void rejectionSaysWhenTheNextTokenArrives() {
        LocalFallbackLimiter limiter = limiter(4, 100);
        admitted(limiter, "k", HUNDRED_PER_MINUTE, 25);

        Decision rejected = limiter.tryAcquire("r", "k", HUNDRED_PER_MINUTE);

        // 25 per minute: one token every 2.4 s.
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterSeconds()).isEqualTo(3);
    }

    @Test
    void refillsOverTime() {
        LocalFallbackLimiter limiter = limiter(4, 100);
        admitted(limiter, "k", HUNDRED_PER_MINUTE, 25);

        now.addAndGet(Duration.ofSeconds(12).toNanos()); // 12 s at 25/min = 5 tokens

        assertThat(admitted(limiter, "k", HUNDRED_PER_MINUTE, 10)).isEqualTo(5);
    }

    @Test
    void callersAndRoutesHaveSeparateBuckets() {
        LocalFallbackLimiter limiter = limiter(4, 100);
        admitted(limiter, "k", HUNDRED_PER_MINUTE, 25);

        assertThat(limiter.tryAcquire("r", "other", HUNDRED_PER_MINUTE).allowed()).isTrue();
        assertThat(limiter.tryAcquire("other-route", "k", HUNDRED_PER_MINUTE).allowed()).isTrue();
    }

    @Test
    void sweepDropsOnlyBucketsThatHaveRefilled() {
        LocalFallbackLimiter limiter = limiter(4, 100);
        limiter.tryAcquire("r", "idle", HUNDRED_PER_MINUTE);       // full again after 2.4 s
        admitted(limiter, "r", "busy", HUNDRED_PER_MINUTE, 25);   // needs a full minute

        now.addAndGet(LocalFallbackLimiter.SWEEP_INTERVAL_NANOS + 1);
        limiter.tryAcquire("r", "trigger", HUNDRED_PER_MINUTE);

        assertThat(limiter.size()).as("busy and trigger remain").isEqualTo(2);
        assertThat(limiter.tryAcquire("r", "busy", HUNDRED_PER_MINUTE).remaining())
                .as("busy kept its state: 10 s refilled about 4 tokens, not 25").isLessThan(10);
    }

    @Test
    void newCallersAreRejectedOnceTheBucketCapIsReached() {
        LocalFallbackLimiter limiter = limiter(1, 2);
        limiter.tryAcquire("r", "a", HUNDRED_PER_MINUTE);
        limiter.tryAcquire("r", "b", HUNDRED_PER_MINUTE);

        assertThat(limiter.tryAcquire("r", "c", HUNDRED_PER_MINUTE).allowed()).isFalse();
        assertThat(limiter.tryAcquire("r", "a", HUNDRED_PER_MINUTE).allowed()).as("known caller still served").isTrue();
        assertThat(limiter.size()).isEqualTo(2);
    }

    @Test
    void concurrentCallersNeverGetMoreThanTheShare() throws InterruptedException {
        LocalFallbackLimiter limiter = new LocalFallbackLimiter(4); // real clock
        LimitPolicy perHour = new LimitPolicy(Algorithm.TOKEN_BUCKET, 400, Duration.ofHours(1));
        AtomicInteger allowed = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        for (int i = 0; i < 1000; i++) {
            pool.submit(() -> {
                if (limiter.tryAcquire("r", "k", perHour).allowed()) {
                    allowed.incrementAndGet();
                }
            });
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        assertThat(allowed.get()).isEqualTo(100);
    }

    @Test
    void instanceCountMustBePositive() {
        assertThatThrownBy(() -> new LocalFallbackLimiter(0)).isInstanceOf(IllegalArgumentException.class);
    }

    private LocalFallbackLimiter limiter(int instances, int maxBuckets) {
        return new LocalFallbackLimiter(instances, maxBuckets, now::get);
    }

    private static int admitted(LocalFallbackLimiter limiter, String caller, LimitPolicy policy, int requests) {
        return admitted(limiter, "r", caller, policy, requests);
    }

    private static int admitted(LocalFallbackLimiter limiter, String route, String caller, LimitPolicy policy, int requests) {
        int allowed = 0;
        for (int i = 0; i < requests; i++) {
            if (limiter.tryAcquire(route, caller, policy).allowed()) {
                allowed++;
            }
        }
        return allowed;
    }
}
