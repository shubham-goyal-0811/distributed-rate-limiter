package dev.ratelimiter.gateway.admin;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Guards {@code /admin/**} with a shared secret sent as {@code X-Admin-Token}.
 *
 * <ul>
 *   <li>No token configured ({@code ratelimiter.admin.token} empty, the default): the admin API
 *       is disabled and answers 403, so a deployment that forgot to set one is closed, not open.</li>
 *   <li>Missing or wrong token: 401.</li>
 * </ul>
 * The path is checked on its decoded segments, the same form request mapping matches on, so
 * {@code /%61dmin/limits} cannot reach the controller without the token. The comparison is
 * constant-time, so response timing does not reveal how much of a guess was right.
 */
@Component
public class AdminTokenFilter implements WebFilter, Ordered {

    public static final String HEADER = "X-Admin-Token";

    private final byte[] token;

    public AdminTokenFilter(@Value("${ratelimiter.admin.token:}") String token) {
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (!isAdminPath(exchange.getRequest().getPath().pathWithinApplication())) {
            return chain.filter(exchange);
        }
        if (token.length == 0) {
            return reject(exchange.getResponse(), HttpStatus.FORBIDDEN, "forbidden",
                    "Admin API disabled: set ratelimiter.admin.token (ADMIN_TOKEN)");
        }
        String provided = exchange.getRequest().getHeaders().getFirst(HEADER);
        if (provided == null || !MessageDigest.isEqual(token, provided.getBytes(StandardCharsets.UTF_8))) {
            return reject(exchange.getResponse(), HttpStatus.UNAUTHORIZED, "unauthorized",
                    "Missing or wrong " + HEADER);
        }
        return chain.filter(exchange);
    }

    /** True when the first non-empty decoded path segment is {@code admin}. */
    static boolean isAdminPath(PathContainer path) {
        for (PathContainer.Element element : path.elements()) {
            if (element instanceof PathContainer.PathSegment segment && !segment.valueToMatch().isEmpty()) {
                return segment.valueToMatch().equals("admin");
            }
        }
        return false;
    }

    private static Mono<Void> reject(ServerHttpResponse response, HttpStatus status, String error, String message) {
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String json = "{\"error\":\"" + error + "\",\"message\":\"" + message + "\"}";
        DataBuffer body = response.bufferFactory().wrap(json.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(body));
    }
}
