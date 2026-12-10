package dev.ratelimiter.gateway.admin;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.PathContainer;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class AdminTokenFilterTest {

    private final AtomicBoolean passed = new AtomicBoolean();
    private final WebFilterChain chain = exchange -> {
        passed.set(true);
        return Mono.empty();
    };

    @Test
    void adminApiIsDisabledWhenNoTokenIsConfigured() {
        MockServerWebExchange exchange = exchange("/admin/limits", "anything");

        StepVerifier.create(new AdminTokenFilter("").filter(exchange, chain)).verifyComplete();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(passed).isFalse();
    }

    @Test
    void correctTokenPasses() {
        MockServerWebExchange exchange = exchange("/admin/limits", "s3cret");

        StepVerifier.create(new AdminTokenFilter("s3cret").filter(exchange, chain)).verifyComplete();

        assertThat(passed).isTrue();
    }

    @Test
    void wrongTokenIs401() {
        MockServerWebExchange exchange = exchange("/admin/limits", "s3cre");

        StepVerifier.create(new AdminTokenFilter("s3cret").filter(exchange, chain)).verifyComplete();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(passed).isFalse();
    }

    @Test
    void gatewayTrafficNeedsNoAdminToken() {
        MockServerWebExchange exchange = exchange("/administrators/list", null);

        StepVerifier.create(new AdminTokenFilter("").filter(exchange, chain)).verifyComplete();

        assertThat(passed).isTrue();
    }

    @Test
    void adminPathIsRecognisedOnDecodedSegments() {
        assertThat(AdminTokenFilter.isAdminPath(PathContainer.parsePath("/admin"))).isTrue();
        assertThat(AdminTokenFilter.isAdminPath(PathContainer.parsePath("/admin/limits"))).isTrue();
        assertThat(AdminTokenFilter.isAdminPath(PathContainer.parsePath("/%61dmin/limits"))).isTrue();
        assertThat(AdminTokenFilter.isAdminPath(PathContainer.parsePath("//admin/limits"))).isTrue();
        assertThat(AdminTokenFilter.isAdminPath(PathContainer.parsePath("/admin;x=1/limits"))).isTrue();
        assertThat(AdminTokenFilter.isAdminPath(PathContainer.parsePath("/anything/admin"))).isFalse();
        assertThat(AdminTokenFilter.isAdminPath(PathContainer.parsePath("/"))).isFalse();
    }

    private static MockServerWebExchange exchange(String path, String token) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get(path);
        if (token != null) {
            request.header(AdminTokenFilter.HEADER, token);
        }
        return MockServerWebExchange.from(request);
    }
}
