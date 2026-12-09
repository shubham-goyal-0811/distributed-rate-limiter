package dev.ratelimiter.gateway.limiter;

import dev.ratelimiter.gateway.IntegrationTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The core claim of the project: N gateway instances sharing one Redis admit exactly the limit,
 * not N x the limit, even when they all hit the same caller's key at the same moment.
 *
 * <p>Each simulated instance has its own Redis connection and its own limiter objects, like a
 * separate gateway pod. 64 threads fire 10x the limit at one key, round-robin across instances.
 * The whole run fits in one window and the refill over it is far below one token, so every
 * algorithm, including the approximate sliding counter (whose estimate is exact while the
 * previous window is empty), must admit exactly the limit. No tolerance is needed here; the
 * counter's approximation error across windows is pinned down in its own test.
 *
 * <p>A control test runs the same load against a naive limiter that checks in Java (GET, compare,
 * SET) and shows it over-admits, i.e. that this harness really does produce the race.
 */
class ConcurrencyCorrectnessTest extends IntegrationTestSupport {

    private static final int INSTANCES = 4;
    private static final int THREADS = 64;
    private static final long LIMIT = 200;
    private static final int REQUESTS = 2_000;
    private static final Duration PERIOD = Duration.ofHours(1);

    @Value("${spring.data.redis.host}")
    String host;

    @Value("${spring.data.redis.port}")
    int port;

    private final List<LettuceConnectionFactory> connections = new ArrayList<>();
    private List<ReactiveStringRedisTemplate> instances;

    @BeforeEach
    void openInstanceConnections() {
        for (int i = 0; i < INSTANCES; i++) {
            LettuceConnectionFactory factory = new LettuceConnectionFactory(host, port);
            factory.afterPropertiesSet();
            factory.start();
            connections.add(factory);
        }
        instances = connections.stream().map(ReactiveStringRedisTemplate::new).toList();
    }

    @AfterEach
    void closeInstanceConnections() {
        connections.forEach(LettuceConnectionFactory::destroy);
    }

    @ParameterizedTest
    @EnumSource(Algorithm.class)
    void instancesSharingRedisAdmitExactlyTheLimit(Algorithm algorithm) throws InterruptedException {
        List<RateLimiter> limiters = instances.stream().map(redis -> limiterFor(algorithm, redis)).toList();
        LimitPolicy policy = new LimitPolicy(algorithm, LIMIT, PERIOD);
        String client = "hot-" + UUID.randomUUID();
        Set<Long> remainingSeen = ConcurrentHashMap.newKeySet();
        avoidWindowBoundary();

        int admitted = fireConcurrently(i -> {
            Decision d = limiters.get(i % INSTANCES).tryAcquire("orders", client, policy).block();
            if (d.allowed()) {
                remainingSeen.add(d.remaining());
            }
            return d.allowed();
        });

        assertThat(admitted).as("admitted across %d instances", INSTANCES).isEqualTo((int) LIMIT);
        // Every admission saw a different count: no two instances ever read the same state
        // and both acted on it (a lost update would repeat a "remaining" value).
        assertThat(remainingSeen).isEqualTo(LongStream.range(0, LIMIT).boxed().collect(Collectors.toSet()));
    }

    /**
     * Control: the same load against a check done in Java instead of in one script. Between one
     * instance's GET and its SET, other instances read the same count, so increments overwrite
     * each other and the count climbs far slower than requests are admitted.
     */
    @Test
    void naiveReadThenWriteFromJavaOverAdmits() throws InterruptedException {
        String key = "naive:" + UUID.randomUUID();

        int admitted = fireConcurrently(i -> {
            ReactiveStringRedisTemplate redis = instances.get(i % INSTANCES);
            String value = redis.opsForValue().get(key).block();
            long count = value == null ? 0 : Long.parseLong(value);
            if (count >= LIMIT) {
                return false;
            }
            redis.opsForValue().set(key, Long.toString(count + 1)).block();
            return true;
        });

        String finalCount = redis.opsForValue().get(key).block();
        System.out.printf("Naive GET-compare-SET admitted %d of %d requests (limit %d); stored count ended at %s%n",
                admitted, REQUESTS, LIMIT, finalCount);
        assertThat(admitted).as("read-then-write races between instances").isGreaterThan((int) LIMIT);
        // The stored count lags far behind what was admitted: those are the lost updates.
        assertThat(Long.parseLong(finalCount)).isLessThan(admitted);
    }

    /**
     * Runs {@code REQUESTS} requests on {@code THREADS} threads, all released at once, and returns
     * how many were admitted. The predicate gets the request index and returns whether it was admitted.
     */
    private int fireConcurrently(IntPredicate request) throws InterruptedException {
        AtomicInteger admitted = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        for (int i = 0; i < REQUESTS; i++) {
            int index = i;
            pool.submit(() -> {
                start.await();
                if (request.test(index)) {
                    admitted.incrementAndGet();
                }
                return null;
            });
        }
        start.countDown(); // release all threads at once
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).as("finished in time").isTrue();
        return admitted.get();
    }

    private static RateLimiter limiterFor(Algorithm algorithm, ReactiveStringRedisTemplate redis) {
        return switch (algorithm) {
            case TOKEN_BUCKET -> new TokenBucketRateLimiter(redis);
            case FIXED_WINDOW -> new FixedWindowRateLimiter(redis);
            case SLIDING_WINDOW_LOG -> new SlidingWindowLogRateLimiter(redis);
            case SLIDING_WINDOW_COUNTER -> new SlidingWindowCounterRateLimiter(redis);
        };
    }

    /** Window algorithms reset at epoch-aligned boundaries; don't start a run right before one. */
    private void avoidWindowBoundary() throws InterruptedException {
        long now = redis.execute(c -> c.serverCommands().time()).next().block();
        long left = PERIOD.toMillis() - now % PERIOD.toMillis();
        if (left < 30_000) {
            Thread.sleep(left + 50);
        }
    }
}
