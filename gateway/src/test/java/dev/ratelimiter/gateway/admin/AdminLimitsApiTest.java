package dev.ratelimiter.gateway.admin;

import dev.ratelimiter.gateway.IntegrationTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.net.URI;

/**
 * The admin API end to end: change a limit over HTTP, and the very next request through the
 * gateway is limited by it, with no restart. IntegrationTestSupport sets FREE on route
 * "upstream" (path /anything) to 3 per minute in application config.
 */
class AdminLimitsApiTest extends IntegrationTestSupport {

    private static final String FREE_KEY = "free-demo-key";

    @Autowired
    WebTestClient client;

    @LocalServerPort
    int port;

    // --- access ---

    @Test
    void missingOrWrongTokenIs401() {
        client.get().uri("/admin/limits").exchange()
                .expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error").isEqualTo("unauthorized");
        client.get().uri("/admin/limits").header(AdminTokenFilter.HEADER, "wrong").exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void percentEncodedAdminPathStillNeedsTheToken() {
        // Absolute URI so the client sends %61 as-is instead of re-encoding it.
        client.put().uri(URI.create("http://localhost:" + port + "/%61dmin/limits/clients/demo-free"))
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"limit\":1,\"period\":\"1m\"}")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    // --- overrides take effect without a restart ---

    @Test
    void clientRouteOverrideAppliesToTheNextRequest() {
        put("/admin/limits/clients/demo-free/routes/upstream", "{\"limit\":1,\"period\":\"1m\"}")
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.scope").isEqualTo("client:demo-free:route:upstream")
                .jsonPath("$.limit").isEqualTo(1)
                .jsonPath("$.period").isEqualTo("PT1M");

        request().expectStatus().isOk().expectHeader().valueEquals("RateLimit-Limit", "1");
        request().expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void routeTierOverrideRaisesTheLimitAndDeleteRestoresTheConfiguredOne() {
        put("/admin/limits/routes/upstream/tiers/FREE", "{\"limit\":50,\"period\":\"PT30S\"}").expectStatus().isOk();
        request().expectStatus().isOk().expectHeader().valueEquals("RateLimit-Limit", "50");

        admin(client.delete().uri("/admin/limits/routes/upstream/tiers/FREE")).expectStatus().isNoContent();
        request().expectHeader().valueEquals("RateLimit-Limit", "3");
    }

    @Test
    void loweringTheLimitBelowCurrentUsageRejectsAtOnce() {
        // Sliding log: the log already holds 2 requests, more than the new limit of 1.
        // (A token bucket instead keeps min(tokens, new capacity): it may admit one more.)
        slidingLog().expectStatus().isOk();
        slidingLog().expectStatus().isOk();

        put("/admin/limits/clients/demo-free/routes/sliding-log", "{\"limit\":1,\"period\":\"1m\"}")
                .expectStatus().isOk();

        slidingLog().expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                .expectHeader().valueEquals("RateLimit-Limit", "1")
                .expectHeader().valueEquals("RateLimit-Remaining", "0");
    }

    @Test
    void clientOverrideDoesNotTouchOtherClients() {
        put("/admin/limits/clients/demo-free", "{\"limit\":1,\"period\":\"1m\"}").expectStatus().isOk();

        client.get().uri("/anything").header("X-API-Key", "paid-demo-key").exchange()
                .expectHeader().valueEquals("RateLimit-Limit", "1000");
    }

    @Test
    void listShowsEveryOverrideByScope() {
        put("/admin/limits/clients/demo-free", "{\"limit\":7,\"period\":\"1m\"}").expectStatus().isOk();
        put("/admin/limits/routes/public/tiers/anonymous", "{\"limit\":9,\"period\":\"10s\"}").expectStatus().isOk();

        admin(client.get().uri("/admin/limits")).expectStatus().isOk()
                .expectBody()
                .jsonPath("$['client:demo-free'].limit").isEqualTo(7)
                .jsonPath("$['client:demo-free'].period").isEqualTo("PT1M")
                .jsonPath("$['route:public:ANONYMOUS'].limit").isEqualTo(9)
                .jsonPath("$['route:public:ANONYMOUS'].period").isEqualTo("PT10S");
    }

    // --- validation ---

    @Test
    void invalidLimitOrPeriodIs400() {
        put("/admin/limits/clients/demo-free", "{\"limit\":0,\"period\":\"1m\"}")
                .expectStatus().isBadRequest().expectBody().jsonPath("$.message").isEqualTo("limit must be a number > 0");
        put("/admin/limits/clients/demo-free", "{\"limit\":5,\"period\":\"soon\"}").expectStatus().isBadRequest();
        put("/admin/limits/clients/demo-free", "{\"limit\":5,\"period\":\"0s\"}").expectStatus().isBadRequest();
        put("/admin/limits/clients/demo-free", "{\"limit\":5}").expectStatus().isBadRequest();
        put("/admin/limits/routes/upstream/tiers/GOLD", "{\"limit\":5,\"period\":\"1m\"}").expectStatus().isBadRequest();
    }

    @Test
    void unknownRouteOrClientIs404AndNothingIsStored() {
        put("/admin/limits/routes/nope/tiers/FREE", "{\"limit\":5,\"period\":\"1m\"}")
                .expectStatus().isNotFound().expectBody().jsonPath("$.message").isEqualTo("Unknown route: nope");
        put("/admin/limits/clients/nobody", "{\"limit\":5,\"period\":\"1m\"}").expectStatus().isNotFound();
        put("/admin/limits/clients/demo-free/routes/nope", "{\"limit\":5,\"period\":\"1m\"}").expectStatus().isNotFound();

        admin(client.get().uri("/admin/limits")).expectStatus().isOk().expectBody().json("{}");
    }

    @Test
    void deletingAMissingOverrideIs404() {
        admin(client.delete().uri("/admin/limits/clients/demo-free")).expectStatus().isNotFound();
    }

    private WebTestClient.ResponseSpec request() {
        return client.get().uri("/anything").header("X-API-Key", FREE_KEY).exchange();
    }

    private WebTestClient.ResponseSpec slidingLog() {
        return client.get().uri("/sliding-log/orders").header("X-API-Key", FREE_KEY).exchange();
    }

    private WebTestClient.ResponseSpec put(String path, String json) {
        return client.put().uri(path).header(AdminTokenFilter.HEADER, ADMIN_TOKEN)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(json).exchange();
    }

    private static WebTestClient.ResponseSpec admin(WebTestClient.RequestHeadersSpec<?> request) {
        return request.header(AdminTokenFilter.HEADER, ADMIN_TOKEN).exchange();
    }
}
