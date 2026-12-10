package dev.ratelimiter.gateway.limiter;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.timelimiter.TimeLimiterRegistry;
import io.lettuce.core.ClientOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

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
}
