package dev.ratelimiter.gateway;

import com.sun.net.httpserver.HttpServer;
import dev.ratelimiter.gateway.overrides.OverrideSync;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

/**
 * Base for tests that need real Redis. One Redis container and one stub upstream are shared
 * by every subclass (singleton pattern), so Spring's cached context stays valid across classes.
 * Redis is flushed, and the in-memory limit overrides reloaded, before each test.
 *
 * Skipped locally without Docker, never in CI (see {@link DockerRequiredCondition}).
 */
@ExtendWith(DockerRequiredCondition.class)
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        // Small limits on the test routes so end-to-end tests can exhaust them quickly.
        "ratelimiter.routes.upstream.tiers.FREE.limit=3",
        "ratelimiter.routes.upstream.tiers.FREE.period=1m",
        "ratelimiter.routes.public.tiers.ANONYMOUS.limit=3",
        "ratelimiter.routes.public.tiers.ANONYMOUS.period=1m",
        // As if behind one proxy (nginx), so tests can set the client IP via X-Forwarded-For.
        "ratelimiter.trusted-proxies=1",
        "ratelimiter.admin.token=" + IntegrationTestSupport.ADMIN_TOKEN,
        // Generous, so a JIT warm-up or GC pause on a CI runner can't turn an exact-count
        // assertion into a fallback decision. RedisOutageTest covers the timeout itself.
        "resilience4j.timelimiter.instances.redis.timeout-duration=2s",
})
public abstract class IntegrationTestSupport {

    protected static final String ADMIN_TOKEN = "test-admin-token";

    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);

    /** Echoes the request path so tests can prove the gateway forwarded it untouched. */
    static final HttpServer UPSTREAM = startUpstream();

    @Autowired
    protected ReactiveStringRedisTemplate redis;

    @Autowired
    protected OverrideSync overrides;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        REDIS.start(); // idempotent; started lazily so skipped classes never touch Docker
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("UPSTREAM_URI", () -> "http://localhost:" + UPSTREAM.getAddress().getPort());
    }

    @BeforeEach
    void flushRedis() {
        redis.getConnectionFactory().getReactiveConnection().serverCommands().flushAll().block();
        // FLUSHALL publishes nothing: drop overrides left in memory by the previous test.
        overrides.reload().block();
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
