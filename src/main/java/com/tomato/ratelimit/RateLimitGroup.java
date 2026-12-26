package com.tomato.ratelimit;

import java.util.Set;
import java.util.regex.Pattern;

/** Which limit a request falls under. Pure rules, unit-tested. */
public enum RateLimitGroup {
    /** Login, register, refresh: counted per IP, to stop password guessing. */
    AUTH,
    /** Placing orders, per customer. */
    ORDERS,
    /** Rider location pings, per rider (normal is 12/min). */
    LOCATION,
    /** Support questions, per user (AI calls cost money). */
    SUPPORT,
    /** Opening tracking streams, per user (stops reconnect storms). */
    TRACK,
    /** Every other /api route, per user. */
    GENERAL;

    private static final Set<String> AUTH_PATHS = Set.of("/api/auth/login", "/api/auth/register", "/api/auth/refresh");
    private static final Pattern LOCATION_PATH = Pattern.compile("^/api/riders/[^/]+/location$");
    private static final Pattern TRACK_PATH = Pattern.compile("^/api/orders/[^/]+/track$");

    /**
     * The group for a request, or null if it is never limited: the payment webhook (protected by its
     * signature; limiting it could drop payments), the eval hook, and anything outside /api (docs, health).
     */
    public static RateLimitGroup of(String method, String path) {
        if (path == null || !path.startsWith("/api/")
                || path.equals("/api/payments/webhook") || path.startsWith("/api/eval/")) {
            return null;
        }
        boolean post = "POST".equalsIgnoreCase(method);
        if (post && AUTH_PATHS.contains(path)) {
            return AUTH;
        }
        if (post && path.equals("/api/orders")) {
            return ORDERS;
        }
        if (post && LOCATION_PATH.matcher(path).matches()) {
            return LOCATION;
        }
        if (post && path.equals("/api/support/ask")) {
            return SUPPORT;
        }
        if ("GET".equalsIgnoreCase(method) && TRACK_PATH.matcher(path).matches()) {
            return TRACK;
        }
        return GENERAL;
    }

    /** Auth routes are always counted per IP, even if a token is sent. */
    public boolean keyedByIp() {
        return this == AUTH;
    }
}
