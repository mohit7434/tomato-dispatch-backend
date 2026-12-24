package com.tomato.payment;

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
public class PaymentRepository {

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record PaymentRow(UUID id, UUID orderId, long amountCents, String currency, String paymentMethod,
                             String status, String transactionId, String note,
                             Instant createdAt, Instant updatedAt) {
    }

    private static final String COLUMNS = """
            SELECT id, order_id, amount_cents, currency, payment_method, status,
                   transaction_id, note, created_at, updated_at
            FROM payments""";

    // ---------- webhook events ----------

    /** Returns 1 if the event is new, 0 if this event id was already processed. */
    public int insertEventIfNew(String eventId, String type, UUID orderId, long amountCents, Instant at) {
        return jdbc.sql("""
                INSERT INTO payment_events (event_id, type, order_id, amount_cents, received_at)
                VALUES (:eventId, :type, :orderId, :amount, :at)
                ON CONFLICT (event_id) DO NOTHING""")
                .param("eventId", eventId)
                .param("type", type)
                .param("orderId", orderId)
                .param("amount", amountCents)
                .param("at", at.atOffset(ZoneOffset.UTC))
                .update();
    }

    public void linkEvent(String eventId, UUID paymentId) {
        jdbc.sql("UPDATE payment_events SET payment_id = :paymentId WHERE event_id = :eventId")
                .param("paymentId", paymentId)
                .param("eventId", eventId)
                .update();
    }

    // ---------- payments: reads ----------

    public Optional<PaymentRow> findById(UUID id) {
        return jdbc.sql(COLUMNS + " WHERE id = :id").param("id", id).query(PaymentRepository::map).optional();
    }

    /** Newest first. status may be null for all payments. */
    public List<PaymentRow> listByStatus(String status, int limit, int offset) {
        return jdbc.sql(COLUMNS + """
                 WHERE (CAST(:status AS TEXT) IS NULL OR status = :status)
                ORDER BY created_at DESC, id
                LIMIT :limit OFFSET :offset""")
                .param("status", status)
                .param("limit", limit)
                .param("offset", offset)
                .query(PaymentRepository::map)
                .list();
    }

    public List<PaymentRow> listByOrder(UUID orderId) {
        return jdbc.sql(COLUMNS + " WHERE order_id = :orderId ORDER BY created_at, id")
                .param("orderId", orderId)
                .query(PaymentRepository::map)
                .list();
    }

    // ---------- payments: locks (always taken after the order row lock) ----------

    public Optional<PaymentRow> lockById(UUID id) {
        return jdbc.sql(COLUMNS + " WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query(PaymentRepository::map)
                .optional();
    }

    public List<PaymentRow> lockByOrderAndStatus(UUID orderId, PaymentStatus status) {
        return jdbc.sql(COLUMNS + " WHERE order_id = :orderId AND status = :status ORDER BY id FOR UPDATE")
                .param("orderId", orderId)
                .param("status", status.name())
                .query(PaymentRepository::map)
                .list();
    }

    // ---------- payments: writes ----------

    public void insert(UUID id, UUID orderId, long amountCents, String method, PaymentStatus status,
                       String transactionId, String note, Instant at) {
        jdbc.sql("""
                INSERT INTO payments (id, order_id, amount_cents, currency, payment_method, status,
                                      transaction_id, note, created_at, updated_at)
                VALUES (:id, :orderId, :amount, 'INR', :method, :status, :transactionId, :note, :at, :at)""")
                .param("id", id)
                .param("orderId", orderId)
                .param("amount", amountCents)
                .param("method", method)
                .param("status", status.name())
                .param("transactionId", transactionId)
                .param("note", note)
                .param("at", at.atOffset(ZoneOffset.UTC))
                .update();
    }

    public void settle(UUID paymentId, PaymentStatus status, String transactionId, String note, Instant at) {
        jdbc.sql("""
                UPDATE payments
                SET status = :status, transaction_id = :transactionId, note = :note, updated_at = :at
                WHERE id = :id""")
                .param("status", status.name())
                .param("transactionId", transactionId)
                .param("note", note)
                .param("at", at.atOffset(ZoneOffset.UTC))
                .param("id", paymentId)
                .update();
    }

    /**
     * Derives orders.payment_status from the order's payments, so it can never drift:
     * any SUCCESS -> PAID, else any REFUND_PENDING -> REFUND_PENDING,
     * else any REFUND_FAILED -> REFUND_FAILED, else any REFUNDED -> REFUNDED, else PENDING.
     */
    public void recomputeOrderPaymentStatus(UUID orderId, Instant at) {
        jdbc.sql("""
                UPDATE orders SET updated_at = :at, payment_status = (
                    SELECT CASE
                        WHEN bool_or(status = 'SUCCESS')        THEN 'PAID'
                        WHEN bool_or(status = 'REFUND_PENDING') THEN 'REFUND_PENDING'
                        WHEN bool_or(status = 'REFUND_FAILED')  THEN 'REFUND_FAILED'
                        WHEN bool_or(status = 'REFUNDED')       THEN 'REFUNDED'
                        ELSE 'PENDING'
                    END
                    FROM payments WHERE order_id = :orderId)
                WHERE id = :orderId""")
                .param("at", at.atOffset(ZoneOffset.UTC))
                .param("orderId", orderId)
                .update();
    }

    private static PaymentRow map(ResultSet rs, int rowNum) throws SQLException {
        return new PaymentRow(
                rs.getObject("id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getLong("amount_cents"),
                rs.getString("currency"),
                rs.getString("payment_method"),
                rs.getString("status"),
                rs.getString("transaction_id"),
                rs.getString("note"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
