package dev.ratelimiter.gateway.limiter;

/**
 * Result of one check-and-consume.
 *
 * @param allowed           whether the request may proceed
 * @param limit             the quota the decision was made against
 * @param remaining         requests still available right now (never negative)
 * @param resetSeconds      seconds until the full quota is available again
 * @param retryAfterSeconds seconds until the next request could be allowed; 0 when allowed
 * @param fallback          null when Redis made the decision; otherwise the route's failure mode,
 *                          which made it instead
 */
public record Decision(boolean allowed, long limit, long remaining, long resetSeconds, long retryAfterSeconds,
                       FailureMode fallback) {

    /** A decision made by Redis. */
    public Decision(boolean allowed, long limit, long remaining, long resetSeconds, long retryAfterSeconds) {
        this(allowed, limit, remaining, resetSeconds, retryAfterSeconds, null);
    }

    public Decision withFallback(FailureMode mode) {
        return new Decision(allowed, limit, remaining, resetSeconds, retryAfterSeconds, mode);
    }
}
