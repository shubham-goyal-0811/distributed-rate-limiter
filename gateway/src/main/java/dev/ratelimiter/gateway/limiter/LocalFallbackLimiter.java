package dev.ratelimiter.gateway.limiter;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * In-memory token bucket used by {@link FailureMode#LOCAL_FALLBACK} while Redis is unavailable.
 *
 * <p>Each instance enforces {@code limit / instances} on its own, so with an even load balancer
 * the fleet admits about the real limit with no shared state. It is an approximation: an
 * uneven spread admits less, and each instance starts with a full bucket when the outage begins.
 *
 * <p>Same semantics as {@code token_bucket.lua}, but in memory and on this instance's clock,
 * which is fine here: no other instance reads this state.
 *
 * <p>Memory is bounded two ways. Buckets that have refilled completely carry no information (a
 * missing bucket starts full), so a sweep drops them at most every {@link #SWEEP_INTERVAL_NANOS}.
 * And at {@code maxBuckets}, new callers are rejected rather than tracked, so a flood of new
 * identities during an outage (e.g. spoofed IPs) cannot exhaust the heap.
 */
public class LocalFallbackLimiter {

    public static final int DEFAULT_MAX_BUCKETS = 100_000;
    static final long SWEEP_INTERVAL_NANOS = 10_000_000_000L;

    private final int instances;
    private final int maxBuckets;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final AtomicLong nextSweep;

    public LocalFallbackLimiter(int instances) {
        this(instances, DEFAULT_MAX_BUCKETS, System::nanoTime);
    }

    LocalFallbackLimiter(int instances, int maxBuckets, LongSupplier nanoClock) {
        if (instances < 1) {
            throw new IllegalArgumentException("ratelimiter.fallback.instances must be >= 1");
        }
        this.instances = instances;
        this.maxBuckets = maxBuckets;
        this.nanoClock = nanoClock;
        this.nextSweep = new AtomicLong(nanoClock.getAsLong() + SWEEP_INTERVAL_NANOS);
    }

    /** This instance's share of {@code limit}: at least 1, so a small limit never blocks everyone. */
    public long localLimit(long limit) {
        return Math.max(1, limit / instances);
    }

    public Decision tryAcquire(String routeId, String callerId, LimitPolicy policy) {
        long now = nanoClock.getAsLong();
        sweepIfDue(now);

        long capacity = localLimit(policy.limit());
        double ratePerNano = (double) capacity / policy.period().toNanos();
        String key = routeId + ":" + callerId;

        if (buckets.size() >= maxBuckets && !buckets.containsKey(key)) {
            return new Decision(false, capacity, 0, 1, 1, FailureMode.LOCAL_FALLBACK);
        }

        Decision[] decision = new Decision[1];
        // compute() runs atomically per key: two threads can't both take the last token.
        buckets.compute(key, (k, bucket) -> {
            double tokens = bucket == null
                    ? capacity
                    : Math.min(capacity, bucket.tokens + Math.max(0, now - bucket.updatedNanos) * ratePerNano);
            boolean allowed = tokens >= 1;
            if (allowed) {
                tokens -= 1;
            }
            long retryAfter = allowed ? 0 : Math.max(1, ceilSeconds((1 - tokens) / ratePerNano));
            long reset = ceilSeconds((capacity - tokens) / ratePerNano);
            decision[0] = new Decision(allowed, capacity, (long) Math.floor(tokens), reset, retryAfter,
                    FailureMode.LOCAL_FALLBACK);
            return new Bucket(tokens, now, capacity, ratePerNano);
        });
        return decision[0];
    }

    int size() {
        return buckets.size();
    }

    private void sweepIfDue(long now) {
        long due = nextSweep.get();
        // One thread wins the CAS and sweeps; the rest carry on.
        if (now - due < 0 || !nextSweep.compareAndSet(due, now + SWEEP_INTERVAL_NANOS)) {
            return;
        }
        for (String key : buckets.keySet()) {
            // Per-key atomic check-and-remove: never drops a bucket another thread just drained.
            buckets.computeIfPresent(key, (k, bucket) -> bucket.isFullAt(now) ? null : bucket);
        }
    }

    private static long ceilSeconds(double nanos) {
        return (long) Math.ceil(Math.max(0, nanos) / 1_000_000_000d);
    }

    private record Bucket(double tokens, long updatedNanos, long capacity, double ratePerNano) {
        boolean isFullAt(long now) {
            return tokens + Math.max(0, now - updatedNanos) * ratePerNano >= capacity;
        }
    }
}
