package dev.ratelimiter.gateway.limiter;

/**
 * What a route does when Redis cannot answer a rate check (error, timeout, or circuit open).
 * Chosen per route: the right answer depends on what the route protects.
 */
public enum FailureMode {
    /** Allow every request. Availability first: a limiter outage must not become an API outage. */
    FAIL_OPEN,
    /** Reject every request with 503. For routes where unlimited traffic is worse than none. */
    FAIL_CLOSED,
    /**
     * Limit in memory on each instance at limit / N (N = configured instance count). The fleet
     * stays near the real limit without any shared state, as long as the load balancer spreads
     * each caller evenly.
     */
    LOCAL_FALLBACK
}
