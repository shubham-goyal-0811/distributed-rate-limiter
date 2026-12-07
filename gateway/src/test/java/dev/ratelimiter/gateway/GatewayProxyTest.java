package dev.ratelimiter.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.reactive.server.WebTestClient;

/** The gateway forwards any path to the upstream unchanged and tags the serving instance. */
class GatewayProxyTest extends IntegrationTestSupport {

    @Autowired
    WebTestClient client;

    @Test
    void forwardsRequestToUpstream() {
        client.get().uri("/orders/42?x=1")
                .header("X-API-Key", "paid-demo-key")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().exists("X-Gateway-Instance")
                .expectBody(String.class).isEqualTo("path=/orders/42?x=1");
    }

    @Test
    void healthEndpointIsServedByGatewayNotProxied() {
        client.get().uri("/actuator/health")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("UP");
    }
}
