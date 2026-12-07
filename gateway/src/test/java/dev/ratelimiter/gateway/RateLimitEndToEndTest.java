package dev.ratelimiter.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;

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
}
