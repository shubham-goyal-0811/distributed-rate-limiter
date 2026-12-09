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
                .expectStatus().isUnauthorized();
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

    @ParameterizedTest
    @CsvSource({
            "/anything,                 upstream,        tb",
            "/fixed-window/orders,      fixed-window,    fw",
            "/sliding-log/orders,       sliding-log,     swl",
            "/sliding-counter/orders,   sliding-counter, swc",
    })
    void eachRouteUsesItsConfiguredAlgorithm(String path, String routeId, String keySuffix) {
        client.get().uri(path).header("X-API-Key", "paid-demo-key").exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("RateLimit-Limit", "1000")
                .expectHeader().valueEquals("RateLimit-Remaining", "999");

        assertThat(redis.hasKey("rl:{" + routeId + ":key:demo-paid}:" + keySuffix).block()).isTrue();
    }

    private WebTestClient.ResponseSpec anonymous(String forwardedFor) {
        return client.get().uri("/public/catalog").header("X-Forwarded-For", forwardedFor).exchange();
    }
}
