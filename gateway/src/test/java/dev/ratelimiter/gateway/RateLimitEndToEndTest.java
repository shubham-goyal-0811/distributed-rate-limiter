package dev.ratelimiter.gateway;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/** Full HTTP path: API key -> policy -> Lua script in Redis -> headers / 429 -> upstream. */
class RateLimitEndToEndTest extends IntegrationTestSupport {

    // IntegrationTestSupport sets FREE on route "upstream" to 3 per minute.
    private static final String FREE_KEY = "free-demo-key";

    @Autowired
    WebTestClient client;

    @Test
    void missingApiKeyIs401() {
        client.get().uri("/anything").exchange()
                .expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error").isEqualTo("unauthorized");
    }

    @Test
    void unknownApiKeyIs401() {
        client.get().uri("/anything").header("X-API-Key", "nope").exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().exists("X-Gateway-Instance");
    }

    @Test
    void allowedRequestIsProxiedWithRateLimitHeaders() {
        client.get().uri("/anything").header("X-API-Key", FREE_KEY).exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("RateLimit-Limit", "3")
                .expectHeader().valueEquals("RateLimit-Remaining", "2")
                .expectHeader().exists("RateLimit-Reset")
                .expectHeader().doesNotExist("Retry-After")
                .expectBody(String.class).isEqualTo("path=/anything");
    }

    @Test
    void requestOverLimitIs429WithRetryAfterAndIsNotProxied() {
        for (int i = 0; i < 3; i++) {
            client.get().uri("/anything").header("X-API-Key", FREE_KEY).exchange().expectStatus().isOk();
        }

        client.get().uri("/anything").header("X-API-Key", FREE_KEY).exchange()
                .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                .expectHeader().valueEquals("RateLimit-Remaining", "0")
                .expectHeader().exists("X-Gateway-Instance")
                .expectHeader().exists("Retry-After")
                .expectBody()
                .jsonPath("$.error").isEqualTo("rate_limited")
                .jsonPath("$.retryAfterSeconds").isNumber();
    }

    @Test
    void paidTierUsesItsOwnLimit() {
        client.get().uri("/anything").header("X-API-Key", "paid-demo-key").exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("RateLimit-Limit", "1000");
    }

    // --- public route: identity API_KEY_OR_IP, ANONYMOUS limited to 3/min in tests ---

    @Test
    void publicRouteWithoutKeyIsLimitedPerIp() {
        for (int i = 0; i < 3; i++) {
            anonymous("203.0.113.7").expectStatus().isOk()
                    .expectHeader().valueEquals("RateLimit-Limit", "3");
        }
        anonymous("203.0.113.7").expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        anonymous("198.51.100.9").expectStatus().isOk(); // different client IP, own bucket
    }

    @Test
    void forgingForwardedForDoesNotEscapeTheLimit() {
        for (int i = 0; i < 3; i++) {
            anonymous("10.9.9." + i + ", 203.0.113.7").expectStatus().isOk();
        }
        anonymous("10.9.9.99, 203.0.113.7").expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void publicRouteWithKeyUsesTheClientsTier() {
        client.get().uri("/public/catalog").header("X-API-Key", "paid-demo-key").exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("RateLimit-Limit", "1000");
    }

    @Test
    void publicRouteWithUnknownKeyIs401NotDowngraded() {
        client.get().uri("/public/catalog").header("X-API-Key", "nope").exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void ipBucketKeyIsNamespaced() {
        anonymous("203.0.113.7").expectStatus().isOk();

        assertThat(redis.hasKey("rl:{public:ip:203.0.113.7}:tb").block()).isTrue();
    }

    // --- algorithm selection: each demo route is configured with a different algorithm ---

    // FREE, not PAID: a key's TTL is the time until it would be back to its initial state, and
    // PAID's token bucket (1000/min) refills one token in 60 ms, so its key could expire before
    // the assertion reads it. FREE on "upstream" is 3/min here: 20 s per token.
    @ParameterizedTest
    @CsvSource({
            "/anything,                 upstream,        tb,  3",
            "/fixed-window/orders,      fixed-window,    fw,  100",
            "/sliding-log/orders,       sliding-log,     swl, 100",
            "/sliding-counter/orders,   sliding-counter, swc, 100",
    })
    void eachRouteUsesItsConfiguredAlgorithm(String path, String routeId, String keySuffix, long limit) {
        client.get().uri(path).header("X-API-Key", FREE_KEY).exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("RateLimit-Limit", Long.toString(limit))
                .expectHeader().valueEquals("RateLimit-Remaining", Long.toString(limit - 1));

        assertThat(redis.hasKey("rl:{" + routeId + ":key:demo-free}:" + keySuffix).block()).isTrue();
    }

    private WebTestClient.ResponseSpec anonymous(String forwardedFor) {
        return client.get().uri("/public/catalog").header("X-Forwarded-For", forwardedFor).exchange();
    }
}
