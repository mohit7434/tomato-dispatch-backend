package com.tomato.support;

/** Why an order is late. ON_TIME means no rule fired; it is never stored. */
public enum DelayReason {
    PAYMENT_PENDING,
    RESTAURANT_SLOW_TO_ACCEPT,
    PREP_OVERRUN,
    NO_RIDER,
    RIDER_SLOW_TO_PICKUP,
    RIDER_OFFLINE,
    IN_TRANSIT_DELAY,
    ON_TIME
}
