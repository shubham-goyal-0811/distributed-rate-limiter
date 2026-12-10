package dev.ratelimiter.gateway.overrides;

import dev.ratelimiter.gateway.IntegrationTestSupport;
import dev.ratelimiter.gateway.config.LimitOverrides;
import dev.ratelimiter.gateway.config.RateLimiterProperties.Limit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Propagation between instances. The Spring app is instance A; each test builds "other
 * instances" with their own Redis connections, like separate gateway pods.
 */
class OverrideSyncTest extends IntegrationTestSupport {

    private static final String SCOPE = LimitOverrides.clientScope("demo-free");
    private static final Limit FIVE_PER_MINUTE = new Limit(5, Duration.ofMinutes(1));

    @Value("${spring.data.redis.host}")
    String host;

    @Value("${spring.data.redis.port}")
    int port;

    @Autowired
    OverrideStore store;

    private final List<LettuceConnectionFactory> connections = new ArrayList<>();
    private final List<OverrideSync> others = new ArrayList<>();

    @AfterEach
    void stopOtherInstances() {
        others.forEach(OverrideSync::stop);
        connections.forEach(LettuceConnectionFactory::destroy);
    }

    @Test
    void storeRoundTripsAnOverride() {
        store.put(SCOPE, FIVE_PER_MINUTE).block();

        assertThat(store.loadAll().block().find(SCOPE)).contains(FIVE_PER_MINUTE);
        assertThat(redis.opsForHash().get(OverrideStore.HASH, SCOPE).block())
                .as("readable in redis-cli").isEqualTo("{\"limit\":5,\"period\":\"PT1M\"}");
    }

    @Test
    void malformedEntryIsSkippedAndTheRestStillLoad() {
        store.put(SCOPE, FIVE_PER_MINUTE).block();
        redis.opsForHash().put(OverrideStore.HASH, "client:typo", "not json").block();
        redis.opsForHash().put(OverrideStore.HASH, "client:zero", "{\"limit\":0,\"period\":\"PT1M\"}").block();

        LimitOverrides loaded = store.loadAll().block();

        assertThat(loaded.byScope()).containsOnlyKeys(SCOPE);
    }

    @Test
    void changePropagatesToAnotherInstanceViaPubSub() {
        // Resync is one hour, so only a pub/sub message can deliver the change in time.
        OverrideSync other = otherInstance(Duration.ofHours(1));

        store.put(SCOPE, FIVE_PER_MINUTE).block();
        assertThat(eventually(() -> other.current().find(SCOPE).isPresent()))
                .as("other instance saw the new override").isTrue();

        store.remove(SCOPE).block();
        assertThat(eventually(() -> other.current().find(SCOPE).isEmpty()))
                .as("other instance saw the removal").isTrue();
    }

    @Test
    void periodicResyncCatchesAChangeWhoseMessageWasMissed() {
        OverrideSync other = otherInstance(Duration.ofMillis(200));

        // Written straight to the hash with no PUBLISH: the same as a message lost while the
        // other instance was disconnected.
        redis.opsForHash().put(OverrideStore.HASH, SCOPE, "{\"limit\":5,\"period\":\"PT1M\"}").block();

        assertThat(eventually(() -> other.current().find(SCOPE).isPresent())).isTrue();
    }

    @Test
    void instanceStartsOnDefaultsWhenRedisIsUnreachable() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        LettuceConnectionFactory factory = connection(host, closedPort);
        OverrideSync sync = new OverrideSync(
                new OverrideStore(new ReactiveStringRedisTemplate(factory)),
                new ReactiveStringRedisTemplate(factory), Duration.ofHours(1));
        others.add(sync);

        long started = System.nanoTime();
        sync.start();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
        assertThat(sync.current()).isEqualTo(LimitOverrides.NONE);
    }

    private OverrideSync otherInstance(Duration resyncInterval) {
        ReactiveStringRedisTemplate template = new ReactiveStringRedisTemplate(connection(host, port));
        OverrideSync sync = new OverrideSync(new OverrideStore(template), template, resyncInterval);
        others.add(sync);
        sync.start();
        // Wait until its subscription is live (it reloads on confirmation), so the test's
        // change cannot race ahead of the SUBSCRIBE.
        redis.opsForHash().put(OverrideStore.HASH, "client:ready-probe", "{\"limit\":1,\"period\":\"PT1S\"}").block();
        redis.convertAndSend(OverrideStore.CHANNEL, "probe").block();
        assertThat(eventually(() -> sync.current().find("client:ready-probe").isPresent())).isTrue();
        redis.opsForHash().remove(OverrideStore.HASH, "client:ready-probe").block();
        redis.convertAndSend(OverrideStore.CHANNEL, "probe").block();
        assertThat(eventually(() -> sync.current().find("client:ready-probe").isEmpty())).isTrue();
        return sync;
    }

    private LettuceConnectionFactory connection(String host, int port) {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(host, port);
        factory.afterPropertiesSet();
        factory.start();
        connections.add(factory);
        return factory;
    }

    /** Polls for up to 5 s; true as soon as the condition holds. */
    private static boolean eventually(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }
}
