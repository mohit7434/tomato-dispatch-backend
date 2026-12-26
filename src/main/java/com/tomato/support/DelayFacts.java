package com.tomato.support;

import com.tomato.order.OrderStatus;

import java.time.Instant;
import java.util.UUID;

/**
 * Everything the delay rules look at, all from real data: the order row, its audit timestamps,
 * and whether the assigned rider is still pinging. A missing timestamp is null.
 *
 * @param expectedTransitSeconds restaurant -> customer travel time from the ETA model
 */
public record DelayFacts(
        UUID orderId,
        OrderStatus status,
        String paymentStatus,
        boolean riderAssigned,
        boolean riderOnline,
        Instant placedAt,
        Instant paidAt,
        Instant acceptedAt,
        Instant readyAt,
        Instant assignedAt,
        Instant pickedUpAt,
        int prepMinutes,
        double expectedTransitSeconds,
        Instant now) {
}
