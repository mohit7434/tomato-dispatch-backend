package com.tomato.tracking;

import com.tomato.order.OrderStatus;
import com.tomato.tracking.EtaCalculator.Eta;
import com.tomato.tracking.EtaCalculator.Input;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class EtaCalculatorTest {

    private final EtaCalculator eta = new EtaCalculator(20, 1.3);
    private final Instant now = Instant.parse("2026-12-26T10:00:00Z");

    // Restaurant, a rider 0.01 deg north (~1.11 km), and a customer 0.02 deg north (~2.22 km).
    private final GeoPoint restaurant = new GeoPoint(18.5204, 73.8567);
    private final GeoPoint rider = new GeoPoint(18.5304, 73.8567);
    private final GeoPoint customer = new GeoPoint(18.5404, 73.8567);

    private Input input(OrderStatus status, boolean assigned, GeoPoint riderPos, Instant acceptedAt) {
        return new Input(status, assigned, riderPos, restaurant, customer, acceptedAt, 15, now);
    }

    // ---------------- distance and speed ----------------

    @Test
    void haversineMatchesKnownDistances() {
        assertThat(EtaCalculator.haversineKm(new GeoPoint(0, 0), new GeoPoint(1, 0))).isCloseTo(111.195, within(0.01));
        // Pune to Mumbai, straight line: about 120.15 km.
        assertThat(EtaCalculator.haversineKm(new GeoPoint(18.5204, 73.8567), new GeoPoint(19.0760, 72.8777)))
                .isCloseTo(120.15, within(0.05));
        assertThat(EtaCalculator.haversineKm(restaurant, restaurant)).isZero();
    }

    @Test
    void travelUsesRoadFactorAndCitySpeed() {
        // 1 deg of latitude = 111.195 km -> x1.3 = 144.55 km at 20 km/h = 7.2277 h.
        assertThat(eta.travelSeconds(new GeoPoint(0, 0), new GeoPoint(1, 0))).isCloseTo(26019.8, within(1.0));
    }

    // ---------------- by order state ----------------

    @Test
    void noRiderYetGivesNoEta() {
        for (OrderStatus s : new OrderStatus[]{OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY}) {
            Eta e = eta.estimate(input(s, false, null, now));
            assertThat(e.etaSeconds()).as(s.name()).isNull();
            assertThat(e.basis()).isEqualTo("NO_RIDER_YET");
        }
    }

    @Test
    void riderAssignedBeforePickupGoesViaTheRestaurant() {
        // 1.112 km + 2.224 km = 3.336 km x 1.3 / 20 km/h = 780.6 s -> 781.
        Eta e = eta.estimate(input(OrderStatus.READY, true, rider, null));
        assertThat(e.etaSeconds()).isEqualTo(781L);
        assertThat(e.basis()).isEqualTo("TO_RESTAURANT_THEN_CUSTOMER");
    }

    @Test
    void afterPickupGoesStraightToTheCustomer() {
        // 1.112 km x 1.3 / 20 km/h = 260.2 s -> 261.
        Eta e = eta.estimate(input(OrderStatus.PICKED_UP, true, rider, null));
        assertThat(e.etaSeconds()).isEqualTo(261L);
        assertThat(e.basis()).isEqualTo("TO_CUSTOMER");
    }

    @Test
    void deliveredIsZeroAndCancelledIsUnknown() {
        assertThat(eta.estimate(input(OrderStatus.DELIVERED, true, rider, null)).etaSeconds()).isZero();
        assertThat(eta.estimate(input(OrderStatus.CANCELLED, true, rider, null)).etaSeconds()).isNull();
    }

    @Test
    void unknownRiderPositionGivesNoEta() {
        assertThat(eta.estimate(input(OrderStatus.READY, true, null, null)).etaSeconds()).isNull();
        Eta e = eta.estimate(input(OrderStatus.PICKED_UP, true, null, null));
        assertThat(e.etaSeconds()).isNull();
        assertThat(e.basis()).isEqualTo("RIDER_POSITION_UNKNOWN");
    }

    // ---------------- preparation time ----------------

    @Test
    void prepLeftIsCountedWhileAccepted() {
        // Accepted 5 minutes ago with 15-minute prep: 10 minutes (600 s) left.
        Input in = input(OrderStatus.ACCEPTED, true, rider, now.minusSeconds(300));
        assertThat(eta.prepLeftSeconds(in)).isCloseTo(600.0, within(0.001));
        // The rider waits for the food: max(260.2 travel, 600 prep) + 520.4 = 1120.4 -> 1121.
        assertThat(eta.estimate(in).etaSeconds()).isEqualTo(1121L);
    }

    @Test
    void prepLeftIsZeroOnceReady() {
        // Accepted a moment ago, but READY means the food is done.
        assertThat(eta.prepLeftSeconds(input(OrderStatus.READY, true, rider, now))).isZero();
    }

    @Test
    void prepLeftNeverGoesNegative() {
        // Accepted an hour ago: prep is long over.
        assertThat(eta.prepLeftSeconds(input(OrderStatus.ACCEPTED, true, rider, now.minusSeconds(3600)))).isZero();
    }

    @Test
    void longerTravelThanPrepIgnoresPrep() {
        // Rider ~10 km away (~2340 s) with only 600 s of prep left: travel decides.
        GeoPoint farRider = new GeoPoint(18.6104, 73.8567);
        Input in = input(OrderStatus.ACCEPTED, true, farRider, now.minusSeconds(300));
        double expected = eta.travelSeconds(farRider, restaurant) + eta.travelSeconds(restaurant, customer);
        assertThat(eta.estimate(in).etaSeconds()).isEqualTo((long) Math.ceil(expected));
    }

    // ---------------- settings ----------------

    @Test
    void rejectsImpossibleSettings() {
        assertThatThrownBy(() -> new EtaCalculator(0, 1.3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EtaCalculator(20, 0.9)).isInstanceOf(IllegalArgumentException.class);
    }
}
