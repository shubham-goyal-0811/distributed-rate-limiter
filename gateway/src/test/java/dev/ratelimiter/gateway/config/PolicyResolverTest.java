package dev.ratelimiter.gateway.config;

import dev.ratelimiter.gateway.config.RateLimiterProperties.Client;
import dev.ratelimiter.gateway.config.RateLimiterProperties.Limit;
import dev.ratelimiter.gateway.config.RateLimiterProperties.RoutePolicy;
import dev.ratelimiter.gateway.limiter.Algorithm;
import dev.ratelimiter.gateway.limiter.LimitPolicy;
import dev.ratelimiter.gateway.limiter.Tier;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PolicyResolverTest {

    private static final Map<Tier, Limit> DEFAULTS = Map.of(
            Tier.ANONYMOUS, new Limit(20, Duration.ofMinutes(1)),
            Tier.FREE, new Limit(100, Duration.ofMinutes(1)),
            Tier.PAID, new Limit(1000, Duration.ofMinutes(1)));

    @Test
    void routeWithoutOverrideUsesTierDefaultAndDefaultAlgorithm() {
        PolicyResolver resolver = resolver(Map.of());

        assertThat(resolver.resolve("orders", Tier.FREE))
                .isEqualTo(new LimitPolicy(Algorithm.TOKEN_BUCKET, 100, Duration.ofMinutes(1)));
    }

    @Test
    void routeTierOverrideWinsOverTierDefault() {
        PolicyResolver resolver = resolver(Map.of("search",
                new RoutePolicy(null, null, Map.of(Tier.FREE, new Limit(10, Duration.ofSeconds(30))))));

        assertThat(resolver.resolve("search", Tier.FREE))
                .isEqualTo(new LimitPolicy(Algorithm.TOKEN_BUCKET, 10, Duration.ofSeconds(30)));
    }

    @Test
    void tierWithoutRouteOverrideFallsBackToDefaultOnOverriddenRoute() {
        PolicyResolver resolver = resolver(Map.of("search",
                new RoutePolicy(null, null, Map.of(Tier.FREE, new Limit(10, Duration.ofSeconds(30))))));

        assertThat(resolver.resolve("search", Tier.PAID).limit()).isEqualTo(1000);
    }

    @Test
    void routeAlgorithmIsUsed() {
        PolicyResolver resolver = resolver(Map.of("search", new RoutePolicy(Algorithm.TOKEN_BUCKET, null, null)));

        assertThat(resolver.resolve("search", Tier.FREE).algorithm()).isEqualTo(Algorithm.TOKEN_BUCKET);
    }

    @Test
    void identityDefaultsToApiKeyAndRouteCanOverride() {
        PolicyResolver resolver = resolver(Map.of("public", new RoutePolicy(null, IdentityMode.IP, null)));

        assertThat(resolver.identityFor("orders")).isEqualTo(IdentityMode.API_KEY);
        assertThat(resolver.identityFor("public")).isEqualTo(IdentityMode.IP);
    }

    @Test
    void missingTierDefaultFailsAtStartup() {
        var props = new RateLimiterProperties(Map.of(), Map.of(Tier.FREE, DEFAULTS.get(Tier.FREE)), Map.of(), 0);

        assertThatThrownBy(() -> new PolicyResolver(props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ANONYMOUS");
    }

    @Test
    void clientLookupByApiKey() {
        var props = new RateLimiterProperties(
                Map.of("k1", new Client("alice", Tier.PAID)), DEFAULTS, Map.of(), 0);
        PolicyResolver resolver = new PolicyResolver(props);

        assertThat(resolver.clientFor("k1")).contains(new Client("alice", Tier.PAID));
        assertThat(resolver.clientFor("nope")).isEmpty();
        assertThat(resolver.clientFor(null)).isEmpty();
    }

    private static PolicyResolver resolver(Map<String, RoutePolicy> routes) {
        return new PolicyResolver(new RateLimiterProperties(Map.of(), DEFAULTS, routes, 0));
    }
}
