package dev.ratelimiter.gateway.config;

/** How a route identifies the caller whose bucket a request is charged to. */
public enum IdentityMode {
    /** X-API-Key required; missing or unknown key -> 401. */
    API_KEY,
    /** Client IP only, ANONYMOUS tier; any API key is ignored. */
    IP,
    /** Known API key -> that client's tier; no key -> client IP, ANONYMOUS tier; unknown key -> 401. */
    API_KEY_OR_IP
}
