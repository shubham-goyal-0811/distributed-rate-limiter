package dev.ratelimiter.gateway.config;

/**
 * Where {@link PolicyResolver} gets the current overrides. Called on every request, so an
 * implementation must answer from memory, never by asking Redis.
 */
@FunctionalInterface
public interface OverrideSource {

    OverrideSource NONE = () -> LimitOverrides.NONE;

    LimitOverrides current();
}
