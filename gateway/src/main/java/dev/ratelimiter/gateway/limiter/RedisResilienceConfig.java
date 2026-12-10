package dev.ratelimiter.gateway.limiter;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.timelimiter.TimeLimiterRegistry;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.resource.Delay;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.data.redis.ClientResourcesBuilderCustomizer;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Wiring for Redis failure handling. Breaker and timeout settings live in application.yml under
 * {@code resilience4j.circuitbreaker.instances.redis} and {@code resilience4j.timelimiter.instances.redis}.
 */
@Configuration(proxyBeanMethods = false)
class RedisResilienceConfig {

    static final String REDIS = "redis";

    @Bean
    LocalFallbackLimiter localFallbackLimiter(@Value("${ratelimiter.fallback.instances:1}") int instances) {
        return new LocalFallbackLimiter(instances);
    }

    @Bean
    RedisGuard redisGuard(CircuitBreakerRegistry breakers, TimeLimiterRegistry timeLimiters,
                          LocalFallbackLimiter localFallbackLimiter) {
        return new RedisGuard(breakers.circuitBreaker(REDIS), timeLimiters.timeLimiter(REDIS), localFallbackLimiter);
    }

    @Bean
    RateLimiterWarmUp rateLimiterWarmUp(List<RateLimiter> limiters, LocalFallbackLimiter localFallbackLimiter,
                                        @Value("${ratelimiter.warm-up.checks:100}") int checksPerLimiter) {
        return new RateLimiterWarmUp(limiters, localFallbackLimiter, checksPerLimiter);
    }

    /**
     * By default Lettuce buffers commands while it reconnects and sends them once Redis is
     * back. For a rate check that is the wrong trade: the caller has long since been given a
     * fallback answer, and replaying a burst of stale checks would consume quota nobody used.
     * REJECT_COMMANDS fails them at once instead, so the fallback is immediate too.
     */
    @Bean
    LettuceClientOptionsBuilderCustomizer rejectCommandsWhileDisconnected() {
        return options -> options.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
    }

    /**
     * Lettuce retries a lost connection with exponential backoff, by default up to 30 s between
     * attempts. After a long outage that could leave the gateway on its fallback for up to 30 s
     * after Redis is back. Capped at 1 s, the connection is back within about a second (the
     * circuit breaker then closes after its own wait), for one cheap connection attempt per
     * second while Redis is down.
     */
    @Bean
    ClientResourcesBuilderCustomizer reconnectAtLeastEverySecond() {
        return resources -> resources.reconnectDelay(
                Delay.exponential(Duration.ofMillis(10), Duration.ofSeconds(1), 2, TimeUnit.MILLISECONDS));
    }
}
