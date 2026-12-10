package dev.ratelimiter.gateway.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Tags every response with the instance that served it ({@code X-Gateway-Instance}), so load
 * balancing and cross-instance behaviour are observable from the outside.
 *
 * <p>Set before the chain runs, so it is on every response: proxied 200s, and also the 401,
 * 429 and admin responses the gateway writes itself. Spring Cloud Gateway's
 * {@code AddResponseHeader} filter adds its header after the chain, and skips it once the
 * response is committed, which is exactly what a 429 written by the rate-limit filter is.
 */
@Component
public class InstanceHeaderFilter implements WebFilter, Ordered {

    public static final String HEADER = "X-Gateway-Instance";

    private final String instance;

    public InstanceHeaderFilter(@Value("${HOSTNAME:local}") String instance) {
        this.instance = instance;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        exchange.getResponse().getHeaders().set(HEADER, instance);
        return chain.filter(exchange);
    }
}
