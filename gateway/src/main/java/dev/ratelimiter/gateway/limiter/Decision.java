package dev.ratelimiter.gateway.limiter;

/**
 * Result of one check-and-consume.
 *
 * @param allowed           whether the request may proceed
 * @param limit             the quota the decision was made against
 * @param remaining         requests still available right now (never negative)
 * @param resetSeconds      seconds until the full quota is available again
 * @param retryAfterSeconds seconds until the next request could be allowed; 0 when allowed
 */
public record Decision(boolean allowed, long limit, long remaining, long resetSeconds, long retryAfterSeconds) {
}
