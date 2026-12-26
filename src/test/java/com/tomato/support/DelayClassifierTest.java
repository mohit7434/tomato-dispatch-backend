package com.tomato.support;

import com.tomato.order.OrderStatus;
import com.tomato.support.DelayClassifier.Assessment;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DelayClassifierTest {

    private final DelayClassifier classifier = new DelayClassifier(DelayThresholds.defaults());
    private final Instant now = Instant.parse("2026-12-26T12:00:00Z");

    private Instant minutesAgo(long m) {
        return now.minusSeconds(m * 60);
    }

    /** A fact sheet; tests override what they need through the builder-like helpers below. */
    private DelayFacts facts(OrderStatus status, String payment, boolean assigned, boolean online,
                             Instant placed, Instant paid, Instant accepted, Instant ready,
                             Instant assignedAt, Instant pickedUp, double transitSeconds) {
        return new DelayFacts(UUID.randomUUID(), status, payment, assigned, online,
                placed, paid, accepted, ready, assignedAt, pickedUp, 15, transitSeconds, now);
    }

    private DelayReason reason(DelayFacts f) {
        return classifier.classify(f).reason();
    }

    // ---------------- PLACED ----------------

    @Test
    void unpaidPastTenMinutesIsPaymentPending() {
        assertThat(reason(facts(OrderStatus.PLACED, "PENDING", false, false,
                minutesAgo(11), null, null, null, null, null, 600))).isEqualTo(DelayReason.PAYMENT_PENDING);
        assertThat(reason(facts(OrderStatus.PLACED, "PENDING", false, false,
                minutesAgo(9), null, null, null, null, null, 600))).isEqualTo(DelayReason.ON_TIME);
    }

    @Test
    void paidButNotAcceptedIsRestaurantSlow() {
        Assessment a = classifier.classify(facts(OrderStatus.PLACED, "PAID", false, false,
                minutesAgo(20), minutesAgo(7), null, null, null, null, 600));
        assertThat(a.reason()).isEqualTo(DelayReason.RESTAURANT_SLOW_TO_ACCEPT);
        assertThat(a.stageMinutes()).isEqualTo(7); // counted from payment, not from placing
        assertThat(reason(facts(OrderStatus.PLACED, "PAID", false, false,
                minutesAgo(20), minutesAgo(3), null, null, null, null, 600))).isEqualTo(DelayReason.ON_TIME);
    }

    // ---------------- ACCEPTED ----------------

    @Test
    void preparingPastPrepPlusGraceIsPrepOverrun() {
        // prep 15 + grace 5 = 20 min allowed.
        assertThat(reason(facts(OrderStatus.ACCEPTED, "PAID", false, false,
                minutesAgo(40), minutesAgo(39), minutesAgo(21), null, null, null, 600)))
                .isEqualTo(DelayReason.PREP_OVERRUN);
        assertThat(reason(facts(OrderStatus.ACCEPTED, "PAID", false, false,
                minutesAgo(40), minutesAgo(39), minutesAgo(19), null, null, null, 600)))
                .isEqualTo(DelayReason.ON_TIME);
    }

    // ---------------- READY ----------------

    @Test
    void readyWithNoRiderIsNoRider() {
        Assessment a = classifier.classify(facts(OrderStatus.READY, "PAID", false, false,
                minutesAgo(40), minutesAgo(39), minutesAgo(30), minutesAgo(7), null, null, 600));
        assertThat(a.reason()).isEqualTo(DelayReason.NO_RIDER);
        assertThat(a.stageMinutes()).isEqualTo(7);
        assertThat(a.detail()).contains("no rider for 7 min");
    }

    @Test
    void readyWithNoRiderJustNowIsOnTime() {
        assertThat(reason(facts(OrderStatus.READY, "PAID", false, false,
                minutesAgo(40), minutesAgo(39), minutesAgo(30), minutesAgo(2), null, null, 600)))
                .isEqualTo(DelayReason.ON_TIME);
    }

    @Test
    void assignedRiderNotPickingUpIsRiderSlow() {
        assertThat(reason(facts(OrderStatus.READY, "PAID", true, true,
                minutesAgo(60), minutesAgo(59), minutesAgo(50), minutesAgo(30), minutesAgo(16), null, 600)))
                .isEqualTo(DelayReason.RIDER_SLOW_TO_PICKUP);
    }

    @Test
    void assignedRiderOfflineBeforePickupIsRiderOffline() {
        assertThat(reason(facts(OrderStatus.READY, "PAID", true, false,
                minutesAgo(60), minutesAgo(59), minutesAgo(50), minutesAgo(30), minutesAgo(2), null, 600)))
                .isEqualTo(DelayReason.RIDER_OFFLINE);
    }

    // ---------------- PICKED_UP ----------------

    @Test
    void onTheWayTooLongIsInTransitDelay() {
        // Expected 10 min x 1.5 = 15 min allowed; 16 min on the way.
        assertThat(reason(facts(OrderStatus.PICKED_UP, "PAID", true, true,
                minutesAgo(80), minutesAgo(79), minutesAgo(70), minutesAgo(50), minutesAgo(45), minutesAgo(16), 600)))
                .isEqualTo(DelayReason.IN_TRANSIT_DELAY);
        assertThat(reason(facts(OrderStatus.PICKED_UP, "PAID", true, true,
                minutesAgo(80), minutesAgo(79), minutesAgo(70), minutesAgo(50), minutesAgo(45), minutesAgo(14), 600)))
                .isEqualTo(DelayReason.ON_TIME);
    }

    @Test
    void riderOfflineAfterPickupWinsOverInTransitDelay() {
        // Both rules would fire: 16 min on the way AND the rider stopped pinging.
        assertThat(reason(facts(OrderStatus.PICKED_UP, "PAID", true, false,
                minutesAgo(80), minutesAgo(79), minutesAgo(70), minutesAgo(50), minutesAgo(45), minutesAgo(16), 600)))
                .isEqualTo(DelayReason.RIDER_OFFLINE);
    }

    // ---------------- never guess ----------------

    @Test
    void missingTimestampsAreNeverCalledLate() {
        assertThat(reason(facts(OrderStatus.ACCEPTED, "PAID", false, false,
                minutesAgo(60), minutesAgo(59), null, null, null, null, 600))).isEqualTo(DelayReason.ON_TIME);
        assertThat(reason(facts(OrderStatus.READY, "PAID", false, false,
                minutesAgo(60), minutesAgo(59), minutesAgo(50), null, null, null, 600))).isEqualTo(DelayReason.ON_TIME);
        assertThat(reason(facts(OrderStatus.PICKED_UP, "PAID", true, true,
                minutesAgo(60), minutesAgo(59), minutesAgo(50), minutesAgo(40), minutesAgo(35), null, 600)))
                .isEqualTo(DelayReason.ON_TIME);
    }

    @Test
    void finishedOrdersAreNotReported() {
        assertThat(reason(facts(OrderStatus.DELIVERED, "PAID", true, false,
                minutesAgo(300), minutesAgo(299), minutesAgo(290), minutesAgo(270), minutesAgo(265), minutesAgo(260), 600)))
                .isEqualTo(DelayReason.ON_TIME);
        assertThat(reason(facts(OrderStatus.CANCELLED, "PENDING", false, false,
                minutesAgo(300), null, null, null, null, null, 600))).isEqualTo(DelayReason.ON_TIME);
    }

    @Test
    void thresholdsAreConfigurable() {
        DelayClassifier strict = new DelayClassifier(new DelayThresholds(10, 5, 5, 1, 15, 1.5));
        DelayFacts f = facts(OrderStatus.READY, "PAID", false, false,
                minutesAgo(40), minutesAgo(39), minutesAgo(30), minutesAgo(2), null, null, 600);
        assertThat(strict.classify(f).reason()).isEqualTo(DelayReason.NO_RIDER);
    }
}
