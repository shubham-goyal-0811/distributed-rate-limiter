package dev.ratelimiter.gateway.limiter;

public enum Tier {
    /** Callers identified by IP only (no API key) on routes that allow it. */
    ANONYMOUS,
    FREE,
    PAID
}
