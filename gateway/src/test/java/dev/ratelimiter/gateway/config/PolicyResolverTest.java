package dev.ratelimiter.gateway.config;

import dev.ratelimiter.gateway.config.RateLimiterProperties.Client;
import dev.ratelimiter.gateway.config.RateLimiterProperties.Limit;
import dev.ratelimiter.gateway.config.RateLimiterProperties.RoutePolicy;
import dev.ratelimiter.gateway.limiter.Algorithm;
import dev.ratelimiter.gateway.limiter.FailureMode;
import dev.ratelimiter.gateway.limiter.LimitPolicy;
import dev.ratelimiter.gateway.limiter.Tier;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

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
                new RoutePolicy(null, null, Map.of(Tier.FREE, new Limit(10, Duration.ofSeconds(30))), null)));

        assertThat(resolver.resolve("search", Tier.FREE))
                .isEqualTo(new LimitPolicy(Algorithm.TOKEN_BUCKET, 10, Duration.ofSeconds(30)));
    }

    @Test
    void tierWithoutRouteOverrideFallsBackToDefaultOnOverriddenRoute() {
        PolicyResolver resolver = resolver(Map.of("search",
                new RoutePolicy(null, null, Map.of(Tier.FREE, new Limit(10, Duration.ofSeconds(30))), null)));

        assertThat(resolver.resolve("search", Tier.PAID).limit()).isEqualTo(1000);
    }

    @Test
    void routeAlgorithmIsUsed() {
        PolicyResolver resolver = resolver(Map.of("search", new RoutePolicy(Algorithm.TOKEN_BUCKET, null, null, null)));

        assertThat(resolver.resolve("search", Tier.FREE).algorithm()).isEqualTo(Algorithm.TOKEN_BUCKET);
    }

    @Test
    void identityDefaultsToApiKeyAndRouteCanOverride() {
        PolicyResolver resolver = resolver(Map.of("public", new RoutePolicy(null, IdentityMode.IP, null, null)));

        assertThat(resolver.identityFor("orders")).isEqualTo(IdentityMode.API_KEY);
        assertThat(resolver.identityFor("public")).isEqualTo(IdentityMode.IP);
    }

    @Test
    void failureModeDefaultsToFailOpenAndRouteCanOverride() {
        PolicyResolver resolver = resolver(Map.of("payments", new RoutePolicy(null, null, null, FailureMode.FAIL_CLOSED)));

        assertThat(resolver.failureModeFor("orders")).isEqualTo(FailureMode.FAIL_OPEN);
        assertThat(resolver.failureModeFor("payments")).isEqualTo(FailureMode.FAIL_CLOSED);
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

    // --- dynamic overrides (Redis), most specific first ---

    private static final Map<String, RoutePolicy> YML_SEARCH_FREE_10 = Map.of("search",
            new RoutePolicy(null, null, Map.of(Tier.FREE, new Limit(10, Duration.ofSeconds(30))), null));

    @Test
    void redisRouteTierOverrideWinsOverYmlRouteOverride() {
        PolicyResolver resolver = resolver(YML_SEARCH_FREE_10, Map.of(
                LimitOverrides.routeScope("search", Tier.FREE), new Limit(7, Duration.ofSeconds(10))));

        assertThat(resolver.resolve("search", "alice", Tier.FREE))
                .isEqualTo(new LimitPolicy(Algorithm.TOKEN_BUCKET, 7, Duration.ofSeconds(10)));
        assertThat(resolver.resolve("search", "alice", Tier.PAID).limit()).as("other tier untouched").isEqualTo(1000);
        assertThat(resolver.resolve("orders", "alice", Tier.FREE).limit()).as("other route untouched").isEqualTo(100);
    }

    @Test
    void clientOverrideAppliesOnEveryRouteAndWinsOverRouteOverrides() {
        PolicyResolver resolver = resolver(YML_SEARCH_FREE_10, Map.of(
                LimitOverrides.routeScope("search", Tier.FREE), new Limit(7, Duration.ofSeconds(10)),
                LimitOverrides.clientScope("alice"), new Limit(500, Duration.ofMinutes(1))));

        assertThat(resolver.resolve("search", "alice", Tier.FREE).limit()).isEqualTo(500);
        assertThat(resolver.resolve("orders", "alice", Tier.FREE).limit()).isEqualTo(500);
        assertThat(resolver.resolve("search", "bob", Tier.FREE).limit()).as("other client").isEqualTo(7);
    }

    @Test
    void clientRouteOverrideWinsOverClientOverride() {
        PolicyResolver resolver = resolver(Map.of(), Map.of(
                LimitOverrides.clientScope("alice"), new Limit(500, Duration.ofMinutes(1)),
                LimitOverrides.clientRouteScope("alice", "search"), new Limit(2, Duration.ofSeconds(1))));

        assertThat(resolver.resolve("search", "alice", Tier.FREE))
                .isEqualTo(new LimitPolicy(Algorithm.TOKEN_BUCKET, 2, Duration.ofSeconds(1)));
        assertThat(resolver.resolve("orders", "alice", Tier.FREE).limit()).isEqualTo(500);
    }

    @Test
    void callerWithoutClientIdIgnoresClientOverrides() {
        PolicyResolver resolver = resolver(Map.of(), Map.of(
                LimitOverrides.clientScope("alice"), new Limit(500, Duration.ofMinutes(1))));

        assertThat(resolver.resolve("public", Tier.ANONYMOUS).limit()).isEqualTo(20);
    }

    @Test
    void overrideChangesLimitButNeverTheRouteAlgorithm() {
        PolicyResolver resolver = resolver(
                Map.of("search", new RoutePolicy(Algorithm.SLIDING_WINDOW_LOG, null, null, null)),
                Map.of(LimitOverrides.clientScope("alice"), new Limit(5, Duration.ofSeconds(1))));

        assertThat(resolver.resolve("search", "alice", Tier.FREE))
                .isEqualTo(new LimitPolicy(Algorithm.SLIDING_WINDOW_LOG, 5, Duration.ofSeconds(1)));
    }

    @Test
    void newSnapshotIsPickedUpOnTheNextResolve() {
        AtomicReference<LimitOverrides> current = new AtomicReference<>(LimitOverrides.NONE);
        PolicyResolver resolver = new PolicyResolver(
                new RateLimiterProperties(Map.of(), DEFAULTS, Map.of(), 0), current::get);

        assertThat(resolver.resolve("orders", "alice", Tier.FREE).limit()).isEqualTo(100);
        current.set(new LimitOverrides(Map.of(LimitOverrides.clientScope("alice"), new Limit(3, Duration.ofMinutes(1)))));
        assertThat(resolver.resolve("orders", "alice", Tier.FREE).limit()).isEqualTo(3);
    }

    private static PolicyResolver resolver(Map<String, RoutePolicy> routes, Map<String, Limit> overrides) {
        LimitOverrides snapshot = new LimitOverrides(overrides);
        return new PolicyResolver(new RateLimiterProperties(Map.of(), DEFAULTS, routes, 0), () -> snapshot);
    }

    private static PolicyResolver resolver(Map<String, RoutePolicy> routes) {
        return new PolicyResolver(new RateLimiterProperties(Map.of(), DEFAULTS, routes, 0));
    }
}
