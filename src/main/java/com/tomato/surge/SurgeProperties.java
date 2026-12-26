package com.tomato.surge;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Surge settings (tomato.surge.*). Surge is a signal only: it never changes order totals.
 * Its one effect is the brief's: dispatch in a busy cell starts with a wider search radius.
 */
@ConfigurationProperties(prefix = "tomato.surge")
public record SurgeProperties(
        boolean enabled,
        long intervalMs,
        int precision,
        int minWaitingOrders,
        double highRatio,
        double severeRatio,
        double highStartKm,
        double severeStartKm) {

    public static SurgeProperties defaults() {
        return new SurgeProperties(true, 30_000, 5, 3, 1.5, 3.0, 5, 8);
    }
}
