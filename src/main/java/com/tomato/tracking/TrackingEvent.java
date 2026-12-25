package com.tomato.tracking;

import java.time.Instant;
import java.util.UUID;

/**
 * One message on an order's tracking stream. Contains no customer personal data:
 * only the order's status, the rider's position and the ETA.
 *
 * @param type        snapshot | status | location | eta (also the SSE event name)
 * @param status      order status; null on location events
 * @param riderLat    rider position; null if unknown or no rider yet
 * @param positionAt  when that position was reported
 * @param etaSeconds  null when no honest ETA can be given (e.g. no rider yet)
 * @param terminal    true once DELIVERED or CANCELLED: the stream closes after this event
 */
public record TrackingEvent(
        String type,
        UUID orderId,
        String status,
        UUID riderId,
        Double riderLat,
        Double riderLng,
        Instant positionAt,
        Long etaSeconds,
        String etaBasis,
        boolean terminal,
        Instant at) {

    public static final String SNAPSHOT = "snapshot";
    public static final String STATUS = "status";
    public static final String LOCATION = "location";
    public static final String ETA = "eta";

    /** A copy of this event under another type name. */
    public TrackingEvent as(String newType) {
        return new TrackingEvent(newType, orderId, status, riderId, riderLat, riderLng, positionAt,
                etaSeconds, etaBasis, terminal, at);
    }
}
