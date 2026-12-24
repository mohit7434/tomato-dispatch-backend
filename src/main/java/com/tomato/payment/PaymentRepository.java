package com.tomato.payment;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PaymentRepository {

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record PendingPayment(UUID id, String transactionId) {
    }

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

    /** Locks the order's open attempt, if there is one. Called after the order row is locked. */
    public Optional<PendingPayment> lockPending(UUID orderId) {
        return jdbc.sql("""
                SELECT id, transaction_id FROM payments
                WHERE order_id = :orderId AND status = 'PENDING'
                FOR UPDATE""")
                .param("orderId", orderId)
                .query((rs, rowNum) -> new PendingPayment(
                        rs.getObject("id", UUID.class),
                        rs.getString("transaction_id")))
                .optional();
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

    public void setOrderPaymentStatus(UUID orderId, String paymentStatus, Instant at) {
        jdbc.sql("UPDATE orders SET payment_status = :ps, updated_at = :at WHERE id = :id")
                .param("ps", paymentStatus)
                .param("at", at.atOffset(ZoneOffset.UTC))
                .param("id", orderId)
                .update();
    }
}
