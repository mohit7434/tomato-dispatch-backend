package com.tomato.support;

import com.tomato.order.OrderStatus;
import com.tomato.rider.RedisKeys;
import com.tomato.tracking.EtaCalculator;
import com.tomato.tracking.GeoPoint;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Builds DelayFacts from the order row, its audit timestamps, and the rider's heartbeat. */
@Repository
public class DelayFactsRepository {

    private static final String SELECT = """
            SELECT o.id, o.status, o.payment_status, o.rider_id, o.created_at,
                   o.drop_lat, o.drop_lng, r.lat AS r_lat, r.lng AS r_lng, r.prep_minutes,
                   min(a.changed_at) FILTER (WHERE a.action = 'PAYMENT_SUCCEEDED')                          AS paid_at,
                   min(a.changed_at) FILTER (WHERE a.from_status = 'PLACED' AND a.to_status = 'ACCEPTED')   AS accepted_at,
                   min(a.changed_at) FILTER (WHERE a.from_status = 'ACCEPTED' AND a.to_status = 'READY')    AS ready_at,
                   max(a.changed_at) FILTER (WHERE a.action = 'RIDER_ASSIGNED')                             AS assigned_at,
                   min(a.changed_at) FILTER (WHERE a.from_status = 'READY' AND a.to_status = 'PICKED_UP')   AS picked_up_at
            FROM orders o
            JOIN restaurants r ON r.id = o.restaurant_id
            LEFT JOIN order_audit a ON a.order_id = o.id
            """;

    private static final String GROUP = " GROUP BY o.id, r.lat, r.lng, r.prep_minutes ";

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final EtaCalculator eta;
    private final Clock clock;

    public DelayFactsRepository(JdbcClient jdbc, StringRedisTemplate redis, EtaCalculator eta, Clock clock) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.eta = eta;
        this.clock = clock;
    }

    /** Orders still in progress, oldest first. */
    public List<DelayFacts> active(int limit) {
        Instant now = clock.instant();
        return jdbc.sql(SELECT + " WHERE o.status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP') "
                        + GROUP + " ORDER BY o.created_at LIMIT :limit")
                .param("limit", limit)
                .query((rs, n) -> map(rs, now))
                .list();
    }

    /** One order, any status (used by support in step 8.2). */
    public Optional<DelayFacts> forOrder(UUID orderId) {
        Instant now = clock.instant();
        return jdbc.sql(SELECT + " WHERE o.id = :id " + GROUP)
                .param("id", orderId)
                .query((rs, n) -> map(rs, now))
                .optional();
    }

    private DelayFacts map(ResultSet rs, Instant now) throws SQLException {
        UUID riderId = rs.getObject("rider_id", UUID.class);
        GeoPoint restaurant = new GeoPoint(rs.getDouble("r_lat"), rs.getDouble("r_lng"));
        GeoPoint drop = new GeoPoint(rs.getDouble("drop_lat"), rs.getDouble("drop_lng"));
        return new DelayFacts(
                rs.getObject("id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getString("payment_status"),
                riderId != null,
                riderId != null && isOnline(riderId),
                instant(rs, "created_at"),
                instant(rs, "paid_at"),
                instant(rs, "accepted_at"),
                instant(rs, "ready_at"),
                instant(rs, "assigned_at"),
                instant(rs, "picked_up_at"),
                rs.getInt("prep_minutes"),
                eta.travelSeconds(restaurant, drop),
                now);
    }

    /** Online = still in the heartbeat set (the 60 s offline sweeper removes silent riders). */
    private boolean isOnline(UUID riderId) {
        return redis.opsForZSet().score(RedisKeys.RIDERS_HEARTBEAT, riderId.toString()) != null;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
