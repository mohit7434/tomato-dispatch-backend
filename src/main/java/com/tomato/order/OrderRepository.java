package com.tomato.order;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class OrderRepository {

    private final JdbcClient jdbc;

    public OrderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record MenuItem(UUID id, UUID restaurantId, String name, long priceCents, boolean available) {
    }

    public record IdemRow(String bodySha256, UUID orderId) {
    }

    public record OrderRow(UUID id, UUID customerId, UUID restaurantId, UUID riderId,
                           String status, String paymentStatus, long totalCents, Instant createdAt) {
    }

    public record ItemRow(String name, long unitPriceCents, int quantity) {
    }

    private static final String ORDER_COLUMNS = """
            SELECT id, customer_id, restaurant_id, rider_id, status, payment_status,
                   total_cents, created_at
            FROM orders WHERE id = :id""";

    public Optional<MenuItem> findMenuItem(UUID id) {
        return jdbc.sql("SELECT id, restaurant_id, name, price_cents, available FROM menu_items WHERE id = :id")
                .param("id", id)
                .query((rs, rowNum) -> new MenuItem(
                        rs.getObject("id", UUID.class),
                        rs.getObject("restaurant_id", UUID.class),
                        rs.getString("name"),
                        rs.getLong("price_cents"),
                        rs.getBoolean("available")))
                .optional();
    }

    public void insertOrder(UUID id, UUID customerId, UUID restaurantId, long totalCents,
                            double dropLat, double dropLng, Instant now) {
        jdbc.sql("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status,
                                    total_cents, drop_lat, drop_lng, created_at, updated_at)
                VALUES (:id, :customerId, :restaurantId, 'PLACED', 'PENDING',
                        :totalCents, :dropLat, :dropLng, :now, :now)""")
                .param("id", id)
                .param("customerId", customerId)
                .param("restaurantId", restaurantId)
                .param("totalCents", totalCents)
                .param("dropLat", dropLat)
                .param("dropLng", dropLng)
                .param("now", now.atOffset(ZoneOffset.UTC))
                .update();
    }

    public void insertItem(UUID orderId, UUID menuItemId, String name, long unitPriceCents, int quantity) {
        jdbc.sql("""
                INSERT INTO order_items (order_id, menu_item_id, item_name, unit_price_cents, quantity)
                VALUES (:orderId, :menuItemId, :name, :unitPriceCents, :quantity)""")
                .param("orderId", orderId)
                .param("menuItemId", menuItemId)
                .param("name", name)
                .param("unitPriceCents", unitPriceCents)
                .param("quantity", quantity)
                .update();
    }

    public void insertAudit(UUID orderId, String fromStatus, String toStatus, String action,
                            UUID actorId, String actorRole, String reason, Instant at) {
        jdbc.sql("""
                INSERT INTO order_audit (order_id, from_status, to_status, changed_at,
                                         action, actor_id, actor_role, reason)
                VALUES (:orderId, :fromStatus, :toStatus, :at, :action, :actorId, :actorRole, :reason)""")
                .param("orderId", orderId)
                .param("fromStatus", fromStatus)
                .param("toStatus", toStatus)
                .param("at", at.atOffset(ZoneOffset.UTC))
                .param("action", action)
                .param("actorId", actorId)
                .param("actorRole", actorRole)
                .param("reason", reason)
                .update();
    }

    public void insertIdempotency(UUID customerId, String idemKey, String bodySha256, UUID orderId, Instant at) {
        jdbc.sql("""
                INSERT INTO idempotency_keys (customer_id, idem_key, body_sha256, order_id, created_at)
                VALUES (:customerId, :idemKey, :bodySha256, :orderId, :at)""")
                .param("customerId", customerId)
                .param("idemKey", idemKey)
                .param("bodySha256", bodySha256)
                .param("orderId", orderId)
                .param("at", at.atOffset(ZoneOffset.UTC))
                .update();
    }

    /** Conditional update: only moves the order if it is still in the expected status. */
    public int updateStatus(UUID id, String fromStatus, String toStatus, Instant at) {
        return jdbc.sql("""
                UPDATE orders SET status = :toStatus, updated_at = :at
                WHERE id = :id AND status = :fromStatus""")
                .param("toStatus", toStatus)
                .param("at", at.atOffset(ZoneOffset.UTC))
                .param("id", id)
                .param("fromStatus", fromStatus)
                .update();
    }

    public Optional<IdemRow> findIdempotency(UUID customerId, String idemKey) {
        return jdbc.sql("""
                SELECT body_sha256, order_id FROM idempotency_keys
                WHERE customer_id = :customerId AND idem_key = :idemKey""")
                .param("customerId", customerId)
                .param("idemKey", idemKey)
                .query((rs, rowNum) -> new IdemRow(
                        rs.getString("body_sha256"),
                        rs.getObject("order_id", UUID.class)))
                .optional();
    }

    public Optional<OrderRow> findOrder(UUID id) {
        return jdbc.sql(ORDER_COLUMNS).param("id", id).query(OrderRepository::mapOrder).optional();
    }

    /** Locks the order row for the rest of the transaction. */
    public Optional<OrderRow> lockOrder(UUID id) {
        return jdbc.sql(ORDER_COLUMNS + " FOR UPDATE").param("id", id).query(OrderRepository::mapOrder).optional();
    }

    /** Newest first. status may be null for all orders. unassigned = READY with no rider yet. */
    public List<OrderRow> listOrders(String status, boolean unassigned, int limit, int offset) {
        return jdbc.sql("""
                SELECT id, customer_id, restaurant_id, rider_id, status, payment_status,
                       total_cents, created_at
                FROM orders
                WHERE (CAST(:status AS TEXT) IS NULL OR status = :status)
                  AND (NOT :unassigned OR (status = 'READY' AND rider_id IS NULL))
                ORDER BY created_at DESC, id
                LIMIT :limit OFFSET :offset""")
                .param("status", status)
                .param("unassigned", unassigned)
                .param("limit", limit)
                .param("offset", offset)
                .query(OrderRepository::mapOrder)
                .list();
    }

    /** One customer's orders, newest first. status may be null for all. */
    public List<OrderRow> listByCustomer(UUID customerId, String status, int limit, int offset) {
        return jdbc.sql("""
                SELECT id, customer_id, restaurant_id, rider_id, status, payment_status,
                       total_cents, created_at
                FROM orders
                WHERE customer_id = :customerId
                  AND (CAST(:status AS TEXT) IS NULL OR status = :status)
                ORDER BY created_at DESC, id
                LIMIT :limit OFFSET :offset""")
                .param("customerId", customerId)
                .param("status", status)
                .param("limit", limit)
                .param("offset", offset)
                .query(OrderRepository::mapOrder)
                .list();
    }

    /** One restaurant's orders, newest first. status may be null for all. */
    public List<OrderRow> listByRestaurant(UUID restaurantId, String status, int limit, int offset) {
        return jdbc.sql("""
                SELECT id, customer_id, restaurant_id, rider_id, status, payment_status,
                       total_cents, created_at
                FROM orders
                WHERE restaurant_id = :restaurantId
                  AND (CAST(:status AS TEXT) IS NULL OR status = :status)
                ORDER BY created_at DESC, id
                LIMIT :limit OFFSET :offset""")
                .param("restaurantId", restaurantId)
                .param("status", status)
                .param("limit", limit)
                .param("offset", offset)
                .query(OrderRepository::mapOrder)
                .list();
    }

    /**
     * READY orders with no rider and no open offer, untouched for at least graceSeconds:
     * their dispatch job was lost or every try failed. Uses idx_orders_ready_unassigned.
     */
    public List<UUID> findStuckReady(int graceSeconds, int limit) {
        return jdbc.sql("""
                SELECT o.id FROM orders o
                WHERE o.status = 'READY' AND o.rider_id IS NULL
                  AND o.updated_at < now() - make_interval(secs => :grace)
                  AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id = o.id AND f.status = 'PENDING')
                ORDER BY o.created_at
                LIMIT :limit""")
                .param("grace", graceSeconds)
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    public record Assignment(UUID riderId, UUID orderId) {
    }

    /** Every delivery in progress, for rebuilding the Redis rider:{id}:orders sets. */
    public List<Assignment> listActiveAssignments(int limit) {
        return jdbc.sql("""
                SELECT rider_id, id FROM orders
                WHERE rider_id IS NOT NULL AND status IN ('READY', 'PICKED_UP')
                LIMIT :limit""")
                .param("limit", limit)
                .query((rs, rowNum) -> new Assignment(
                        rs.getObject("rider_id", UUID.class),
                        rs.getObject("id", UUID.class)))
                .list();
    }

    /** Sets the rider only if the order is still READY and unassigned. */
    public boolean assignRider(UUID orderId, UUID riderId, Instant at) {
        return jdbc.sql("""
                UPDATE orders SET rider_id = :riderId, updated_at = :at
                WHERE id = :id AND status = 'READY' AND rider_id IS NULL""")
                .param("riderId", riderId)
                .param("at", at.atOffset(ZoneOffset.UTC))
                .param("id", orderId)
                .update() == 1;
    }

    public record RiderDelivery(UUID orderId, String status, UUID restaurantId, String restaurantName,
                                double pickupLat, double pickupLng, double dropLat, double dropLng,
                                Instant createdAt) {
    }

    /** A rider's deliveries still in progress: assigned and not yet delivered. */
    public List<RiderDelivery> listActiveForRider(UUID riderId) {
        return jdbc.sql("""
                SELECT o.id, o.status, o.restaurant_id, r.name, r.lat, r.lng, o.drop_lat, o.drop_lng, o.created_at
                FROM orders o JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.rider_id = :riderId AND o.status IN ('READY', 'PICKED_UP')
                ORDER BY o.created_at""")
                .param("riderId", riderId)
                .query((rs, rowNum) -> new RiderDelivery(
                        rs.getObject("id", UUID.class),
                        rs.getString("status"),
                        rs.getObject("restaurant_id", UUID.class),
                        rs.getString("name"),
                        rs.getDouble("lat"),
                        rs.getDouble("lng"),
                        rs.getDouble("drop_lat"),
                        rs.getDouble("drop_lng"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    public List<ItemRow> findItems(UUID orderId) {
        return jdbc.sql("""
                SELECT item_name, unit_price_cents, quantity FROM order_items
                WHERE order_id = :orderId ORDER BY id""")
                .param("orderId", orderId)
                .query((rs, rowNum) -> new ItemRow(
                        rs.getString("item_name"),
                        rs.getLong("unit_price_cents"),
                        rs.getInt("quantity")))
                .list();
    }

    private static OrderRow mapOrder(ResultSet rs, int rowNum) throws SQLException {
        return new OrderRow(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getObject("rider_id", UUID.class),
                rs.getString("status"),
                rs.getString("payment_status"),
                rs.getLong("total_cents"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
