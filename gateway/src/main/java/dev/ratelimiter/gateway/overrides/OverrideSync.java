package dev.ratelimiter.gateway.overrides;

import dev.ratelimiter.gateway.config.LimitOverrides;
import dev.ratelimiter.gateway.config.OverrideSource;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.ReactiveSubscription.Message;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps this instance's in-memory copy of the overrides in step with Redis.
 *
 * <p>Requests read {@link #current()}, a plain memory read, so overrides add no Redis call to
 * the request path. The copy is reloaded whole from {@link OverrideStore} when:
 * <ol>
 *   <li>the instance starts (bounded wait, so a Redis outage cannot block startup);</li>
 *   <li>the pub/sub subscription is confirmed, which covers any change made between the
 *       first load and the moment the subscription became active;</li>
 *   <li>a message arrives on {@code rl:config:changed}, normally within milliseconds of a change;</li>
 *   <li>every {@code ratelimiter.overrides.resync-interval} (default 30 s). Redis pub/sub is
 *       fire-and-forget: a message sent while this instance was disconnected is lost, not
 *       queued. The periodic reload bounds how long a missed message can leave it stale.</li>
 * </ol>
 * Reloads go through {@code switchMap}: a newer trigger cancels a reload still in flight, so an
 * old response can never overwrite a newer one.
 */
@Component
public class OverrideSync implements OverrideSource {

    private static final Logger log = LoggerFactory.getLogger(OverrideSync.class);
    private static final Duration STARTUP_LOAD_TIMEOUT = Duration.ofSeconds(5);

    private final OverrideStore store;
    private final ReactiveStringRedisTemplate redis;
    private final Duration resyncInterval;
    private final AtomicReference<LimitOverrides> current = new AtomicReference<>(LimitOverrides.NONE);
    private Disposable subscription;

    public OverrideSync(OverrideStore store, ReactiveStringRedisTemplate redis,
                        @Value("${ratelimiter.overrides.resync-interval:30s}") Duration resyncInterval) {
        this.store = store;
        this.redis = redis;
        this.resyncInterval = resyncInterval;
    }

    @Override
    public LimitOverrides current() {
        return current.get();
    }

    /** Reads the overrides from Redis now and makes them current. */
    public Mono<LimitOverrides> reload() {
        return store.loadAll().doOnNext(current::set);
    }

    @PostConstruct
    void start() {
        // Start with the overrides already loaded if Redis answers in time. If it doesn't, start
        // on the application.yml limits; the subscription and resync below catch up later.
        reload().timeout(STARTUP_LOAD_TIMEOUT)
                .onErrorResume(e -> {
                    log.warn("Could not load limit overrides at startup, using configured defaults: {}", e.toString());
                    return Mono.empty();
                })
                .block();

        // defer: each retry builds a fresh listener container instead of reusing a failed one.
        Flux<String> changes = Mono.defer(() -> redis.listenToChannelLater(OverrideStore.CHANNEL))
                // Emits once Redis has confirmed the subscription: reload then, then on each message.
                .flatMapMany(messages -> messages.map(Message::getMessage).startWith("subscribed"))
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1)).maxBackoff(Duration.ofSeconds(30))
                        .doBeforeRetry(s -> log.warn("Override subscription failed, retrying: {}", s.failure().toString())));
        Flux<String> resync = Flux.interval(resyncInterval).map(tick -> "resync");

        subscription = Flux.merge(changes, resync)
                .switchMap(trigger -> reload().onErrorResume(e -> {
                    log.warn("Could not reload limit overrides ({}), keeping the current ones: {}", trigger, e.toString());
                    return Mono.empty();
                }))
                .subscribe();
    }

    @PreDestroy
    void stop() {
        if (subscription != null) {
            subscription.dispose();
        }
    }
}
