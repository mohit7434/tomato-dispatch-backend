package com.tomato.support;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Delay rule thresholds, from tomato.support.delay.* in application.yml. */
@ConfigurationProperties(prefix = "tomato.support.delay")
public record DelayThresholds(
        int paymentPendingMinutes,
        int acceptMinutes,
        int prepGraceMinutes,
        int noRiderMinutes,
        int pickupMinutes,
        double transitFactor) {

    /** The defaults from the plan. */
    public static DelayThresholds defaults() {
        return new DelayThresholds(10, 5, 5, 5, 15, 1.5);
    }
}
