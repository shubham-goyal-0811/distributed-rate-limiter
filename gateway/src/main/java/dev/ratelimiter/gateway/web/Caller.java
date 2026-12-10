package dev.ratelimiter.gateway.web;

import dev.ratelimiter.gateway.limiter.Tier;

/**
 * Who a request is charged to.
 *
 * @param id       bucket identity, namespaced so the two kinds can never collide:
 *                 {@code key:<clientId>} or {@code ip:<address or IPv6 /64>}
 * @param tier     which tier's limit applies
 * @param clientId the API-key client's id, or null for a caller identified by IP. Per-client
 *                 limit overrides are looked up by this id.
 */
public record Caller(String id, Tier tier, String clientId) {

    public static Caller client(String clientId, Tier tier) {
        return new Caller("key:" + clientId, tier, clientId);
    }

    public static Caller ip(String ipBucket) {
        return new Caller("ip:" + ipBucket, Tier.ANONYMOUS, null);
    }
}
