package dev.ratelimiter.gateway.web;

import dev.ratelimiter.gateway.config.IdentityMode;
import dev.ratelimiter.gateway.config.PolicyResolver;
import dev.ratelimiter.gateway.config.RateLimiterProperties;
import dev.ratelimiter.gateway.limiter.Tier;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Resolves the {@link Caller} for a request according to the route's {@link IdentityMode}. */
@Component
public class CallerResolver {

    public static final String API_KEY_HEADER = "X-API-Key";
    static final String X_FORWARDED_FOR = "X-Forwarded-For";

    private final PolicyResolver policies;
    private final int trustedProxies;

    public CallerResolver(PolicyResolver policies, RateLimiterProperties properties) {
        this.policies = policies;
        this.trustedProxies = properties.trustedProxies();
    }

    /** Empty means the caller must be rejected with 401. */
    public Optional<Caller> resolve(ServerWebExchange exchange, IdentityMode mode) {
        String apiKey = exchange.getRequest().getHeaders().getFirst(API_KEY_HEADER);
        boolean hasKey = StringUtils.hasText(apiKey);
        return switch (mode) {
            case API_KEY -> byApiKey(apiKey);
            case IP -> Optional.of(byIp(exchange));
            // An unknown key is rejected rather than silently downgraded to IP: a typo'd or
            // revoked key should fail loudly, not quietly get anonymous limits.
            case API_KEY_OR_IP -> hasKey ? byApiKey(apiKey) : Optional.of(byIp(exchange));
        };
    }

    private Optional<Caller> byApiKey(String apiKey) {
        return policies.clientFor(apiKey).map(c -> new Caller("key:" + c.id(), c.tier()));
    }

    private Caller byIp(ServerWebExchange exchange) {
        return new Caller("ip:" + clientIp(exchange), Tier.ANONYMOUS);
    }

    /**
     * Each trusted proxy appends the address it received the request from to X-Forwarded-For,
     * so with N trusted proxies the client is the N-th entry from the right. Everything to the
     * left of it was written by the client and can be forged, so it is never used. If there are
     * fewer entries than trusted proxies, the request did not come through them: fall back to
     * the socket address.
     */
    String clientIp(ServerWebExchange exchange) {
        String candidate;
        List<String> hops = forwardedFor(exchange);
        if (trustedProxies > 0 && hops.size() >= trustedProxies) {
            candidate = hops.get(hops.size() - trustedProxies);
        } else {
            InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
            candidate = remote == null ? null
                    : remote.getAddress() != null ? remote.getAddress().getHostAddress() : remote.getHostString();
        }
        return ClientIp.parse(candidate).map(ClientIp::bucketId).orElse(ClientIp.UNKNOWN);
    }

    private static List<String> forwardedFor(ServerWebExchange exchange) {
        List<String> hops = new ArrayList<>();
        // Multiple X-Forwarded-For headers are equivalent to one comma-joined header.
        for (String header : exchange.getRequest().getHeaders().getOrEmpty(X_FORWARDED_FOR)) {
            for (String hop : header.split(",")) {
                if (!hop.isBlank()) {
                    hops.add(hop.trim());
                }
            }
        }
        return hops;
    }
}
