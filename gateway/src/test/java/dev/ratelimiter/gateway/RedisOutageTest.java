package dev.ratelimiter.gateway;

import dev.ratelimiter.gateway.limiter.RedisGuard;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;

import static dev.ratelimiter.gateway.web.RateLimitGatewayFilterFactory.FALLBACK_HEADER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

/**
 * Redis stops answering mid-run, then comes back. Each demo route must behave as its failure
 * mode says, the circuit breaker must open and then close again, and nothing must hang.
 *
 * <p>Redis is paused ({@code docker pause}), not stopped: the TCP connection stays up but
 * nothing answers, so every check runs into the timeout. That is the harder case; a stopped
 * Redis fails fast instead (covered end to end by scripts/chaos-check.sh).
 *
 * <p>Its own Redis container and Spring context, so pausing Redis can't disturb other tests.
 */
@ExtendWith(DockerRequiredCondition.class)
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "ratelimiter.routes.upstream.tiers.FREE.limit=4",
        "ratelimiter.routes.upstream.tiers.FREE.period=1m",
        "ratelimiter.fallback.instances=2",                    // LOCAL_FALLBACK: 4 / 2 = 2 here
        "resilience4j.timelimiter.instances.redis.timeout-duration=300ms",
        "resilience4j.circuitbreaker.instances.redis.sliding-window-size=10",
        "resilience4j.circuitbreaker.instances.redis.minimum-number-of-calls=5",
        "resilience4j.circuitbreaker.instances.redis.wait-duration-in-open-state=1s",
        "resilience4j.circuitbreaker.instances.redis.permitted-number-of-calls-in-half-open-state=2",
})
class RedisOutageTest {

    // Route failure modes come from application.yml:
    //   /anything (upstream)  LOCAL_FALLBACK
    //   /fixed-window/**      FAIL_CLOSED
    //   /sliding-log/**       FAIL_OPEN
    private static final String FREE_KEY = "free-demo-key";
    private static final Duration TIMEOUT = Duration.ofMillis(300);

    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);

    @Autowired
    WebTestClient client;

    @Autowired
    RedisGuard guard;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        REDIS.start();
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("UPSTREAM_URI", () -> "http://localhost:" + IntegrationTestSupport.UPSTREAM.getAddress().getPort());
    }

    @AfterEach
    void resumeRedis() {
        if (isPaused()) {
            DockerClientFactory.instance().client().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
    }

    @Test
    void eachRouteFollowsItsFailureModeAndEverythingRecovers() throws InterruptedException {
        // Healthy: Redis decides.
        get("/anything").expectStatus().isOk()
                .expectHeader().doesNotExist(FALLBACK_HEADER)
                .expectHeader().valueEquals("RateLimit-Limit", "4");

        DockerClientFactory.instance().client().pauseContainerCmd(REDIS.getContainerId()).exec();

        // FAIL_OPEN: forwarded, no count to report.
        get("/sliding-log/orders").expectStatus().isOk()
                .expectHeader().valueEquals(FALLBACK_HEADER, "FAIL_OPEN")
                .expectHeader().doesNotExist("RateLimit-Limit");

        // FAIL_CLOSED: 503, come back when the breaker next tries Redis (1 s).
        get("/fixed-window/orders").expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().valueEquals(FALLBACK_HEADER, "FAIL_CLOSED")
                .expectHeader().valueEquals("Retry-After", "1")
                .expectBody().jsonPath("$.error").isEqualTo("rate_limiter_unavailable");

        // LOCAL_FALLBACK: this instance's share, 4 / 2 = 2, then 429.
        for (int i = 0; i < 2; i++) {
            get("/anything").expectStatus().isOk()
                    .expectHeader().valueEquals(FALLBACK_HEADER, "LOCAL_FALLBACK")
                    .expectHeader().valueEquals("RateLimit-Limit", "2");
        }
        get("/anything").expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                .expectHeader().valueEquals(FALLBACK_HEADER, "LOCAL_FALLBACK");

        // 1 success, then timeouts: over 50% failed once the minimum 5 calls were recorded.
        assertThat(guard.breakerState()).isEqualTo(CircuitBreaker.State.OPEN);

        // Open breaker: Redis is skipped, so the answer no longer waits for the timeout.
        long started = System.nanoTime();
        get("/sliding-log/orders").expectHeader().valueEquals(FALLBACK_HEADER, "FAIL_OPEN");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(TIMEOUT.dividedBy(2));

        DockerClientFactory.instance().client().unpauseContainerCmd(REDIS.getContainerId()).exec();

        // After the 1 s wait the breaker lets 2 trial calls through; both succeed, so it closes.
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (guard.breakerState() != CircuitBreaker.State.CLOSED && System.nanoTime() < deadline) {
            Thread.sleep(200);
            get("/sliding-log/orders").expectStatus().isOk();
        }
        assertThat(guard.breakerState()).isEqualTo(CircuitBreaker.State.CLOSED);

        // Redis decides again. (Remaining may be lower than expected: the checks that timed out
        // during the pause were already sent, and Redis ran them when it resumed.)
        get("/anything")
                .expectHeader().doesNotExist(FALLBACK_HEADER)
                .expectHeader().valueEquals("RateLimit-Limit", "4");
    }

    private WebTestClient.ResponseSpec get(String path) {
        return client.get().uri(path).header("X-API-Key", FREE_KEY).exchange();
    }

    private static boolean isPaused() {
        return Boolean.TRUE.equals(DockerClientFactory.instance().client()
                .inspectContainerCmd(REDIS.getContainerId()).exec().getState().getPaused());
    }
}
