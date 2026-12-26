package com.tomato.support;

import com.tomato.order.OrderStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Classifies why an order is late, from timestamps only. Pure rules, fully unit-tested.
 * Never guesses: if a timestamp it needs is missing, the order counts as ON_TIME.
 *
 * <p>One rule per stage, checked against the order's current status:
 * <ul>
 *   <li>PLACED, unpaid: PAYMENT_PENDING. PLACED, paid: RESTAURANT_SLOW_TO_ACCEPT.</li>
 *   <li>ACCEPTED: PREP_OVERRUN.</li>
 *   <li>READY, no rider: NO_RIDER. READY, rider assigned: RIDER_OFFLINE, else RIDER_SLOW_TO_PICKUP.</li>
 *   <li>PICKED_UP: RIDER_OFFLINE first (a rider who stopped pinging), else IN_TRANSIT_DELAY.</li>
 * </ul>
 */
@Component
public class DelayClassifier {

    private final DelayThresholds t;

    public DelayClassifier(DelayThresholds thresholds) {
        this.t = thresholds;
    }

    public record Assessment(DelayReason reason, long stageMinutes, String detail) {
        static Assessment onTime() {
            return new Assessment(DelayReason.ON_TIME, 0, "On time");
        }
    }

    public Assessment classify(DelayFacts f) {
        return switch (f.status()) {
            case PLACED -> placed(f);
            case ACCEPTED -> accepted(f);
            case READY -> ready(f);
            case PICKED_UP -> pickedUp(f);
            case DELIVERED, CANCELLED -> Assessment.onTime(); // finished: nothing to report
        };
    }

    private Assessment placed(DelayFacts f) {
        if (!"PAID".equals(f.paymentStatus())) {
            long m = minutesSince(f.placedAt(), f.now());
            return m > t.paymentPendingMinutes()
                    ? late(DelayReason.PAYMENT_PENDING, m,
                    "Placed " + m + " min ago and still unpaid (threshold " + t.paymentPendingMinutes() + " min)")
                    : Assessment.onTime();
        }
        Instant since = f.paidAt() != null ? f.paidAt() : f.placedAt();
        long m = minutesSince(since, f.now());
        return m > t.acceptMinutes()
                ? late(DelayReason.RESTAURANT_SLOW_TO_ACCEPT, m,
                "Paid " + m + " min ago, restaurant hasn't accepted (threshold " + t.acceptMinutes() + " min)")
                : Assessment.onTime();
    }

    private Assessment accepted(DelayFacts f) {
        long m = minutesSince(f.acceptedAt(), f.now());
        long limit = (long) f.prepMinutes() + t.prepGraceMinutes();
        return m > limit
                ? late(DelayReason.PREP_OVERRUN, m,
                "Preparing for " + m + " min; expected " + f.prepMinutes() + " min + " + t.prepGraceMinutes() + " min grace")
                : Assessment.onTime();
    }

    private Assessment ready(DelayFacts f) {
        if (!f.riderAssigned()) {
            long m = minutesSince(f.readyAt(), f.now());
            return m > t.noRiderMinutes()
                    ? late(DelayReason.NO_RIDER, m,
                    "READY but no rider for " + m + " min (threshold " + t.noRiderMinutes() + " min)")
                    : Assessment.onTime();
        }
        long m = minutesSince(f.assignedAt(), f.now());
        if (!f.riderOnline() && f.assignedAt() != null) {
            return late(DelayReason.RIDER_OFFLINE, m, "Assigned rider stopped sending location before pickup");
        }
        return m > t.pickupMinutes()
                ? late(DelayReason.RIDER_SLOW_TO_PICKUP, m,
                "Rider assigned " + m + " min ago, not picked up yet (threshold " + t.pickupMinutes() + " min)")
                : Assessment.onTime();
    }

    private Assessment pickedUp(DelayFacts f) {
        long m = minutesSince(f.pickedUpAt(), f.now());
        // Checked first: a rider who stopped pinging explains the lateness better than "slow".
        if (!f.riderOnline() && f.pickedUpAt() != null) {
            return late(DelayReason.RIDER_OFFLINE, m, "Rider stopped sending location after pickup");
        }
        if (f.pickedUpAt() == null || f.expectedTransitSeconds() <= 0) {
            return Assessment.onTime();
        }
        double allowedSeconds = f.expectedTransitSeconds() * t.transitFactor();
        double elapsedSeconds = Duration.between(f.pickedUpAt(), f.now()).toMillis() / 1000.0;
        long expectedMin = Math.round(f.expectedTransitSeconds() / 60.0);
        return elapsedSeconds > allowedSeconds
                ? late(DelayReason.IN_TRANSIT_DELAY, m,
                "On the way for " + m + " min; expected about " + expectedMin + " min")
                : Assessment.onTime();
    }

    /** Whole minutes since a time. -1 if the time is unknown, which no rule treats as late. */
    static long minutesSince(Instant since, Instant now) {
        if (since == null) {
            return -1;
        }
        return Math.max(0, Duration.between(since, now).toMinutes());
    }

    private static Assessment late(DelayReason reason, long minutes, String detail) {
        return new Assessment(reason, Math.max(0, minutes), detail);
    }
}
