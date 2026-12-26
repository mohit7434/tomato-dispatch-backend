package com.tomato.support;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.tracking.TrackingEvent;
import com.tomato.tracking.TrackingService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * The four read-only tools support answers are built from (and, in step 8.3, the tools Gemini may call).
 * Every tool checks the caller may see the order first: a customer only their own, an admin any.
 * No tool returns a customer's name, phone, email or address.
 */
@Component
public class SupportTools {

    /** Who is asking. Tools are bound to this, never to anything the question says. */
    public record Caller(UUID id, Role role) {
    }

    public record OrderInfo(UUID orderId, String status, String paymentStatus, long total,
                            Instant createdAt, String restaurantName) {
    }

    public record OrderEvent(Instant at, String action, String fromStatus, String toStatus, String reason) {
    }

    public record RiderLocation(boolean riderAssigned, Double lat, Double lng, Instant reportedAt, boolean online) {
    }

    public record EtaInfo(Long etaSeconds, String basis) {
    }

    private final JdbcClient jdbc;
    private final TrackingService tracking;
    private final DelayFactsRepository facts;

    public SupportTools(JdbcClient jdbc, TrackingService tracking, DelayFactsRepository facts) {
        this.jdbc = jdbc;
        this.tracking = tracking;
        this.facts = facts;
    }

    // ---------------- tool 1: get_order ----------------

    public OrderInfo getOrder(UUID orderId, Caller caller) {
        requireAccess(orderId, caller);
        return jdbc.sql("""
                SELECT o.id, o.status, o.payment_status, o.total_cents, o.created_at, r.name
                FROM orders o JOIN restaurants r ON r.id = o.restaurant_id WHERE o.id = :id""")
                .param("id", orderId)
                .query((rs, n) -> new OrderInfo(
                        rs.getObject("id", UUID.class),
                        rs.getString("status"),
                        rs.getString("payment_status"),
                        rs.getLong("total_cents"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                        rs.getString("name")))
                .single();
    }

    // ---------------- tool 2: get_order_events ----------------

    /** The order's timeline from the audit log, oldest first. Actor ids are left out. */
    public List<OrderEvent> getOrderEvents(UUID orderId, Caller caller) {
        requireAccess(orderId, caller);
        return jdbc.sql("""
                SELECT changed_at, action, from_status, to_status, reason FROM order_audit
                WHERE order_id = :id ORDER BY changed_at, id""")
                .param("id", orderId)
                .query((rs, n) -> new OrderEvent(
                        rs.getObject("changed_at", OffsetDateTime.class).toInstant(),
                        rs.getString("action"),
                        rs.getString("from_status"),
                        rs.getString("to_status"),
                        rs.getString("reason")))
                .list();
    }

    // ---------------- tool 3: get_rider_location ----------------

    /** Only while a rider is assigned and the order isn't finished. */
    public RiderLocation getRiderLocation(UUID orderId, Caller caller) {
        requireAccess(orderId, caller);
        TrackingEvent state = state(orderId);
        boolean active = "READY".equals(state.status()) || "PICKED_UP".equals(state.status());
        if (state.riderId() == null || !active) {
            return new RiderLocation(false, null, null, null, false);
        }
        boolean online = facts.forOrder(orderId).map(DelayFacts::riderOnline).orElse(false);
        return new RiderLocation(true, state.riderLat(), state.riderLng(), state.positionAt(), online);
    }

    // ---------------- tool 4: get_eta ----------------

    public EtaInfo getEta(UUID orderId, Caller caller) {
        requireAccess(orderId, caller);
        TrackingEvent state = state(orderId);
        return new EtaInfo(state.etaSeconds(), state.etaBasis());
    }

    // ---------------- access ----------------

    /** A customer only their own order; an admin any. Anyone else: 404, so orders can't be probed. */
    public void requireAccess(UUID orderId, Caller caller) {
        UUID customer = tracking.customerOf(orderId).orElseThrow(SupportTools::notFound);
        boolean allowed = caller.role() == Role.ADMIN
                || (caller.role() == Role.CUSTOMER && customer.equals(caller.id()));
        if (!allowed) {
            throw notFound();
        }
    }

    /** The customer's order in progress, else their most recent one. */
    public UUID latestOrderOf(UUID customerId) {
        return jdbc.sql("""
                SELECT id FROM orders WHERE customer_id = :c
                ORDER BY (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP')) DESC, created_at DESC
                LIMIT 1""")
                .param("c", customerId)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NO_ORDERS", "You have no orders yet"));
    }

    private TrackingEvent state(UUID orderId) {
        return tracking.currentState(orderId, TrackingEvent.STATUS).orElseThrow(SupportTools::notFound);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
    }
}
