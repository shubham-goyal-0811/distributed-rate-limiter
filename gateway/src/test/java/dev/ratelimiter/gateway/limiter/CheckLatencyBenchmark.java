package dev.ratelimiter.gateway.limiter;

import dev.ratelimiter.gateway.IntegrationTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntSupplier;

/**
 * Indicative latency of one rate-limit check (client to Redis, script, reply), per algorithm,
 * next to a plain Redis PING over the same connection as the network baseline.
 *
 * <p>Opt-in, never part of the normal build: {@code ./mvnw test -Dtest=CheckLatencyBenchmark -Dbenchmark=true}.
 * It measures sequential calls from one thread, so it shows the cost of a single check, not
 * throughput under load (that is the k6 benchmark milestone). Results depend heavily on where
 * Redis runs; always report them with the environment.
 */
@EnabledIfSystemProperty(named = "benchmark", matches = "true")
class CheckLatencyBenchmark extends IntegrationTestSupport {

    private static final int WARMUP = 5_000;
    private static final int MEASURED = 20_000;
    private static final int CLIENTS = 200; // spreads keys; each client stays under its limit

    @Autowired
    List<RateLimiter> limiters;

    @Test
    void measureCheckLatency() {
        // 1000/min per client: every measured call is an allowed check, the common path.
        // Sliding log callers hold at most (WARMUP + MEASURED) / CLIENTS = 125 entries.
        System.out.printf("%n%-24s %9s %9s %9s %9s %9s%n", "operation (us)", "p50", "p90", "p99", "p99.9", "max");
        report("redis PING (baseline)", () -> {
            redis.execute(c -> c.ping()).blockLast();
            return 1;
        });
        for (RateLimiter limiter : limiters) {
            LimitPolicy policy = new LimitPolicy(limiter.algorithm(), 1_000, Duration.ofMinutes(1));
            int[] i = {0};
            report(limiter.algorithm().name(), () -> {
                String client = "bench-" + (i[0]++ % CLIENTS);
                return limiter.tryAcquire("bench", client, policy).block().allowed() ? 1 : 0;
            });
        }
    }

    private static void report(String name, IntSupplier call) {
        for (int i = 0; i < WARMUP; i++) {
            call.getAsInt();
        }
        long[] micros = new long[MEASURED];
        int allowed = 0;
        for (int i = 0; i < MEASURED; i++) {
            long start = System.nanoTime();
            allowed += call.getAsInt();
            micros[i] = (System.nanoTime() - start) / 1_000;
        }
        if (allowed != MEASURED) {
            throw new IllegalStateException(name + ": expected every measured call to be allowed, got " + allowed);
        }
        Arrays.sort(micros);
        System.out.printf("%-24s %9d %9d %9d %9d %9d%n", name,
                pct(micros, 50), pct(micros, 90), pct(micros, 99), pct(micros, 99.9), micros[micros.length - 1]);
    }

    private static long pct(long[] sorted, double p) {
        int index = (int) Math.ceil(p / 100 * sorted.length) - 1;
        return sorted[Math.max(0, index)];
    }
}
