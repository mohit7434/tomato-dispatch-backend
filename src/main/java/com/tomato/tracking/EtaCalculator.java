package com.tomato.tracking;

import com.tomato.order.OrderStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * ETA for live tracking. Pure arithmetic: no database, no Redis, so it is fully unit-tested.
 *
 * <p>Model (from the brief): straight-line Haversine distance x a road factor, at a fixed
 * city speed, plus any food preparation still left.
 * <ul>
 *   <li>No rider yet, rider position unknown, or CANCELLED: null (we don't invent an ETA).</li>
 *   <li>Rider assigned, food not picked up: max(rider to restaurant, prep left) + restaurant to customer.</li>
 *   <li>PICKED_UP: rider to customer.</li>
 *   <li>DELIVERED: 0.</li>
 * </ul>
 * Prep left is counted only while ACCEPTED; once READY the food is done, so it is 0.
 */
@Component
public class EtaCalculator {

    /** Mean Earth radius in km (IUGG). */
    static final double EARTH_RADIUS_KM = 6371.0088;

    private final double speedKmh;
    private final double roadFactor;

    public EtaCalculator(@Value("${tomato.eta.speed-kmh:20}") double speedKmh,
                         @Value("${tomato.eta.road-factor:1.3}") double roadFactor) {
        if (speedKmh <= 0) {
            throw new IllegalArgumentException("tomato.eta.speed-kmh must be > 0");
        }
        if (roadFactor < 1) {
            throw new IllegalArgumentException("tomato.eta.road-factor must be >= 1");
        }
        this.speedKmh = speedKmh;
        this.roadFactor = roadFactor;
    }

    /** Everything the ETA depends on. rider may be null if the position is unknown. */
    public record Input(OrderStatus status, boolean riderAssigned, GeoPoint rider, GeoPoint restaurant,
                        GeoPoint drop, Instant acceptedAt, int prepMinutes, Instant now) {
    }

    /** etaSeconds is null when no honest ETA can be given. basis says which formula was used. */
    public record Eta(Long etaSeconds, String basis) {
        static Eta unknown(String basis) {
            return new Eta(null, basis);
        }
    }

    public Eta estimate(Input in) {
        return switch (in.status()) {
            case DELIVERED -> new Eta(0L, "DELIVERED");
            case CANCELLED -> Eta.unknown("CANCELLED");
            case PICKED_UP -> in.rider() == null
                    ? Eta.unknown("RIDER_POSITION_UNKNOWN")
                    : new Eta(ceil(travelSeconds(in.rider(), in.drop())), "TO_CUSTOMER");
            case PLACED, ACCEPTED, READY -> beforePickup(in);
        };
    }

    private Eta beforePickup(Input in) {
        if (!in.riderAssigned()) {
            return Eta.unknown("NO_RIDER_YET");
        }
        if (in.rider() == null) {
            return Eta.unknown("RIDER_POSITION_UNKNOWN");
        }
        double toRestaurant = travelSeconds(in.rider(), in.restaurant());
        double prepLeft = prepLeftSeconds(in);
        double toCustomer = travelSeconds(in.restaurant(), in.drop());
        // The rider can't leave the restaurant before the food is ready.
        return new Eta(ceil(Math.max(toRestaurant, prepLeft) + toCustomer), "TO_RESTAURANT_THEN_CUSTOMER");
    }

    /** Prep time still left. 0 once READY, and never negative. */
    double prepLeftSeconds(Input in) {
        if (in.status() != OrderStatus.ACCEPTED || in.acceptedAt() == null) {
            return 0;
        }
        Instant ready = in.acceptedAt().plus(Duration.ofMinutes(in.prepMinutes()));
        return Math.max(0, Duration.between(in.now(), ready).toMillis() / 1000.0);
    }

    /** Road travel time: straight-line distance x road factor, at the city speed. */
    public double travelSeconds(GeoPoint from, GeoPoint to) {
        return haversineKm(from, to) * roadFactor / speedKmh * 3600.0;
    }

    /** Great-circle distance in kilometres. */
    static double haversineKm(GeoPoint a, GeoPoint b) {
        double lat1 = Math.toRadians(a.lat());
        double lat2 = Math.toRadians(b.lat());
        double dLat = lat2 - lat1;
        double dLng = Math.toRadians(b.lng() - a.lng());
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * EARTH_RADIUS_KM * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    private static long ceil(double seconds) {
        return (long) Math.ceil(seconds);
    }
}
