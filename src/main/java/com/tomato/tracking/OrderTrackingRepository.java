package com.tomato.tracking;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/** Reads what tracking needs about an order, in one query. */
@Repository
public class OrderTrackingRepository {

    private final JdbcClient jdbc;

    public OrderTrackingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record OrderContext(UUID orderId, UUID customerId, String status, UUID riderId,
                               GeoPoint restaurant, GeoPoint drop, int prepMinutes, Instant acceptedAt) {
    }

    public Optional<OrderContext> find(UUID orderId) {
        return jdbc.sql("""
                SELECT o.id, o.customer_id, o.status, o.rider_id, o.drop_lat, o.drop_lng,
                       r.lat AS r_lat, r.lng AS r_lng, r.prep_minutes,
                       (SELECT max(a.changed_at) FROM order_audit a
                         WHERE a.order_id = o.id AND a.from_status = 'PLACED' AND a.to_status = 'ACCEPTED') AS accepted_at
                FROM orders o JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.id = :id""")
                .param("id", orderId)
                .query((rs, rowNum) -> {
                    OffsetDateTime accepted = rs.getObject("accepted_at", OffsetDateTime.class);
                    return new OrderContext(
                            rs.getObject("id", UUID.class),
                            rs.getObject("customer_id", UUID.class),
                            rs.getString("status"),
                            rs.getObject("rider_id", UUID.class),
                            new GeoPoint(rs.getDouble("r_lat"), rs.getDouble("r_lng")),
                            new GeoPoint(rs.getDouble("drop_lat"), rs.getDouble("drop_lng")),
                            rs.getInt("prep_minutes"),
                            accepted == null ? null : accepted.toInstant());
                })
                .optional();
    }
}
