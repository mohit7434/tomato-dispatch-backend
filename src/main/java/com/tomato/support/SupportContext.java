package com.tomato.support;

import com.tomato.support.DelayClassifier.Assessment;
import com.tomato.support.SupportTools.EtaInfo;
import com.tomato.support.SupportTools.OrderEvent;
import com.tomato.support.SupportTools.OrderInfo;
import com.tomato.support.SupportTools.RiderLocation;

import java.util.List;

/**
 * Everything an answer may use, all gathered from the four tools and the delay classifier.
 * An answer is built only from this, so it can never state something the data doesn't say.
 *
 * @param prepLeftMinutes food preparation still expected, or null if unknown or not preparing
 */
public record SupportContext(
        OrderInfo order,
        List<OrderEvent> events,
        RiderLocation rider,
        EtaInfo eta,
        Assessment delay,
        Long prepLeftMinutes) {

    /**
     * The reason given when the order was cancelled or rejected, if any. Only the row that actually
     * moved the order into CANCELLED counts: later rows such as REFUND_REQUESTED (CANCELLED -> CANCELLED)
     * carry their own reason text and must not replace the restaurant's or customer's words.
     */
    public String cancelReason() {
        return events.stream()
                .filter(e -> "CANCELLED".equals(e.toStatus()) && !"CANCELLED".equals(e.fromStatus()))
                .map(OrderEvent::reason)
                .filter(r -> r != null && !r.isBlank())
                .reduce((first, second) -> second)
                .orElse(null);
    }

    public boolean rejectedByRestaurant() {
        return events.stream().anyMatch(e -> "RESTAURANT_REJECTED".equals(e.action()));
    }
}
