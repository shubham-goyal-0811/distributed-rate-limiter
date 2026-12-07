package dev.ratelimiter.gateway;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

/**
 * Milestone 1 contract: the gateway forwards any path to the upstream unchanged
 * and tags the response with the serving instance.
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
class GatewayProxyTest {

    // Stub upstream on an ephemeral port: echoes the request path so we can
    // prove the gateway forwards it untouched. JDK built-in, no extra deps.
    private static final HttpServer upstream = startUpstream();

    @Autowired
    WebTestClient client;

    @DynamicPropertySource
    static void upstreamUri(DynamicPropertyRegistry registry) {
        registry.add("UPSTREAM_URI", () -> "http://localhost:" + upstream.getAddress().getPort());
    }

    @AfterAll
    static void stopUpstream() {
        upstream.stop(0);
    }

    @Test
    void forwardsRequestToUpstream() {
        client.get().uri("/orders/42?x=1")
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

    private static HttpServer startUpstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                byte[] body = ("path=" + exchange.getRequestURI()).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
