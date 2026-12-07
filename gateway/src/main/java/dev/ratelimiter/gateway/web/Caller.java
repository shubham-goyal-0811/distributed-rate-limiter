package dev.ratelimiter.gateway.web;

import dev.ratelimiter.gateway.limiter.Tier;

/**
 * Who a request is charged to.
 *
 * @param id   bucket identity, namespaced so the two kinds can never collide:
 *             {@code key:<clientId>} or {@code ip:<address or IPv6 /64>}
 * @param tier which tier's limit applies
 */
public record Caller(String id, Tier tier) {
}
