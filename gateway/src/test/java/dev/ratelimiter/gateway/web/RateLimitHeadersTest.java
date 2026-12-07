package dev.ratelimiter.gateway.web;

import dev.ratelimiter.gateway.limiter.Decision;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitHeadersTest {

    @Test
    void allowedResponseHasRateLimitHeadersButNoRetryAfter() {
        HttpHeaders headers = new HttpHeaders();

        RateLimitHeaders.apply(headers, new Decision(true, 100, 42, 35, 0));

        assertThat(headers.getFirst("RateLimit-Limit")).isEqualTo("100");
        assertThat(headers.getFirst("RateLimit-Remaining")).isEqualTo("42");
        assertThat(headers.getFirst("RateLimit-Reset")).isEqualTo("35");
        assertThat(headers.containsKey(HttpHeaders.RETRY_AFTER)).isFalse();
    }

    @Test
    void rejectedResponseAddsRetryAfter() {
        HttpHeaders headers = new HttpHeaders();

        RateLimitHeaders.apply(headers, new Decision(false, 100, 0, 60, 2));

        assertThat(headers.getFirst("RateLimit-Remaining")).isEqualTo("0");
        assertThat(headers.getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("2");
    }

    @Test
    void remainingIsNeverNegative() {
        HttpHeaders headers = new HttpHeaders();

        RateLimitHeaders.apply(headers, new Decision(false, 100, -3, 60, 1));

        assertThat(headers.getFirst("RateLimit-Remaining")).isEqualTo("0");
    }
}
