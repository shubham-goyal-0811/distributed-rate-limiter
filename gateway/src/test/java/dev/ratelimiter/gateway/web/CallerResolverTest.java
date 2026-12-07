package dev.ratelimiter.gateway.web;

import dev.ratelimiter.gateway.config.IdentityMode;
import dev.ratelimiter.gateway.config.PolicyResolver;
import dev.ratelimiter.gateway.config.RateLimiterProperties;
import dev.ratelimiter.gateway.config.RateLimiterProperties.Client;
import dev.ratelimiter.gateway.config.RateLimiterProperties.Limit;
import dev.ratelimiter.gateway.limiter.Tier;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class CallerResolverTest {

    private static final String SOCKET_IP = "10.0.0.5";

    @Test
    void apiKeyModeUsesKnownKey() {
        assertThat(resolver(0).resolve(exchange("k1"), IdentityMode.API_KEY))
                .contains(new Caller("key:alice", Tier.PAID));
    }

    @Test
    void apiKeyModeRejectsMissingOrUnknownKey() {
        assertThat(resolver(0).resolve(exchange(null), IdentityMode.API_KEY)).isEmpty();
        assertThat(resolver(0).resolve(exchange("bogus"), IdentityMode.API_KEY)).isEmpty();
    }

    @Test
    void ipModeIgnoresApiKeyAndUsesAnonymousTier() {
        assertThat(resolver(0).resolve(exchange("k1"), IdentityMode.IP))
                .contains(new Caller("ip:" + SOCKET_IP, Tier.ANONYMOUS));
    }

    @Test
    void keyOrIpModeFallsBackToIpWithoutKey() {
        assertThat(resolver(0).resolve(exchange(null), IdentityMode.API_KEY_OR_IP))
                .contains(new Caller("ip:" + SOCKET_IP, Tier.ANONYMOUS));
        assertThat(resolver(0).resolve(exchange("k1"), IdentityMode.API_KEY_OR_IP))
                .contains(new Caller("key:alice", Tier.PAID));
    }

    @Test
    void keyOrIpModeRejectsUnknownKeyInsteadOfDowngrading() {
        assertThat(resolver(0).resolve(exchange("bogus"), IdentityMode.API_KEY_OR_IP)).isEmpty();
    }

    @Test
    void withoutTrustedProxiesForwardedForIsIgnored() {
        assertThat(resolver(0).clientIp(exchange(null, "6.6.6.6"))).isEqualTo(SOCKET_IP);
    }

    @Test
    void withOneTrustedProxyTheRightmostEntryIsTheClient() {
        // Client forged "6.6.6.6"; nginx appended the real address it saw.
        assertThat(resolver(1).clientIp(exchange(null, "6.6.6.6, 203.0.113.7"))).isEqualTo("203.0.113.7");
    }

    @Test
    void forgedEntriesCannotChangeTheBucket() {
        CallerResolver resolver = resolver(1);

        assertThat(resolver.clientIp(exchange(null, "1.1.1.1, 203.0.113.7")))
                .isEqualTo(resolver.clientIp(exchange(null, "2.2.2.2, 3.3.3.3, 203.0.113.7")));
    }

    @Test
    void withTwoTrustedProxiesTheSecondFromRightIsTheClient() {
        // e.g. CDN -> nginx -> gateway: CDN appends client, nginx appends CDN.
        assertThat(resolver(2).clientIp(exchange(null, "6.6.6.6, 203.0.113.7, 198.51.100.1")))
                .isEqualTo("203.0.113.7");
    }

    @Test
    void multipleForwardedForHeadersAreTreatedAsOneList() {
        assertThat(resolver(1).clientIp(exchange(null, "6.6.6.6", "203.0.113.7"))).isEqualTo("203.0.113.7");
    }

    @Test
    void fewerEntriesThanTrustedProxiesFallsBackToSocketAddress() {
        assertThat(resolver(2).clientIp(exchange(null, "203.0.113.7"))).isEqualTo(SOCKET_IP);
    }

    @Test
    void nonIpValueFromTrustedPositionBecomesUnknown() {
        assertThat(resolver(1).clientIp(exchange(null, "evil.example.com"))).isEqualTo("unknown");
    }

    private static CallerResolver resolver(int trustedProxies) {
        var properties = new RateLimiterProperties(
                Map.of("k1", new Client("alice", Tier.PAID)),
                Arrays.stream(Tier.values()).collect(Collectors.toMap(t -> t, t -> new Limit(10, Duration.ofMinutes(1)))),
                Map.of(),
                trustedProxies);
        return new CallerResolver(new PolicyResolver(properties), properties);
    }

    private static MockServerWebExchange exchange(String apiKey, String... forwardedFor) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get("/x")
                .remoteAddress(new InetSocketAddress(SOCKET_IP, 40000));
        if (apiKey != null) {
            request.header(CallerResolver.API_KEY_HEADER, apiKey);
        }
        if (forwardedFor.length > 0) {
            request.header(CallerResolver.X_FORWARDED_FOR, forwardedFor);
        }
        return MockServerWebExchange.from(request);
    }
}
