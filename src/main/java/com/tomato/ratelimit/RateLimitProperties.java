package com.tomato.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Rate limit settings (tomato.rate-limit.*), each overridable by an environment variable.
 * Each limit is a token bucket: up to N requests at once, refilled at N per minute.
 */
@ConfigurationProperties(prefix = "tomato.rate-limit")
public record RateLimitProperties(
        boolean enabled,
        /** Use the first X-Forwarded-For address as the client IP. Only behind a proxy you trust. */
        boolean trustForwardedFor,
        int authPerMinute,
        int ordersPerMinute,
        int locationPerMinute,
        int supportPerMinute,
        int trackPerMinute,
        int generalPerMinute) {

    public int perMinute(RateLimitGroup group) {
        return switch (group) {
            case AUTH -> authPerMinute;
            case ORDERS -> ordersPerMinute;
            case LOCATION -> locationPerMinute;
            case SUPPORT -> supportPerMinute;
            case TRACK -> trackPerMinute;
            case GENERAL -> generalPerMinute;
        };
    }
}
