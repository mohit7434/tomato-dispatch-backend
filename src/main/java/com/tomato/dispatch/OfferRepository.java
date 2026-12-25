package com.tomato.dispatch;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Offer rows. Postgres constraints (V1, V5) are what make offers race-safe. */
@Repository
public class OfferRepository {

    private final JdbcClient jdbc;

    public OfferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record PendingOffer(UUID id, UUID orderId) {
    }

    public record CreatedOffer(UUID id, OffsetDateTime expiresAt) {
    }

    /** Unlocked read. Callers then lock order -> offer in that order. */
    public List<PendingOffer> findPendingByRider(UUID riderId) {
        return jdbc.sql("SELECT id, order_id FROM offers WHERE rider_id = :riderId AND status = 'PENDING'")
                .param("riderId", riderId)
                .query((rs, rowNum) -> new PendingOffer(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class)))
                .list();
    }

    public boolean hasPending(UUID orderId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM offers WHERE order_id = :orderId AND status = 'PENDING')")
                .param("orderId", orderId)
                .query(Boolean.class)
                .single();
    }

    /**
     * Inserts a PENDING offer that expires ttlSeconds from now, by the database clock.
     * Throws DuplicateKeyException if the order already has an open offer, the rider already has one,
     * or this rider was offered this order before.
     */
    public CreatedOffer insertPending(UUID orderId, UUID riderId, int ttlSeconds) {
        UUID id = UUID.randomUUID();
        OffsetDateTime expiresAt = jdbc.sql("""
                INSERT INTO offers (id, order_id, rider_id, status, expires_at)
                VALUES (:id, :orderId, :riderId, 'PENDING', now() + make_interval(secs => :ttl))
                RETURNING expires_at""")
                .param("id", id)
                .param("orderId", orderId)
                .param("riderId", riderId)
                .param("ttl", ttlSeconds)
                .query(OffsetDateTime.class)
                .single();
        return new CreatedOffer(id, expiresAt);
    }

    public record OfferRef(UUID id, UUID orderId, UUID riderId) {
    }

    /** What accept/decline need, read while holding the offer lock. expired uses the database clock. */
    public record LockedOffer(String status, UUID riderId, boolean expired) {
    }

    public record ActiveOffer(UUID offerId, UUID orderId) {
    }

    public Optional<OfferRef> findRef(UUID offerId) {
        return jdbc.sql("SELECT id, order_id, rider_id FROM offers WHERE id = :id")
                .param("id", offerId)
                .query((rs, rowNum) -> new OfferRef(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class)))
                .optional();
    }

    /** Locks the offer. Call only after the order row is locked. */
    public Optional<LockedOffer> lockForDecision(UUID offerId) {
        return jdbc.sql("SELECT status, rider_id, (expires_at <= now()) AS expired FROM offers WHERE id = :id FOR UPDATE")
                .param("id", offerId)
                .query((rs, rowNum) -> new LockedOffer(
                        rs.getString("status"),
                        rs.getObject("rider_id", UUID.class),
                        rs.getBoolean("expired")))
                .optional();
    }

    /** PDF test hook: the rider's offers that can still be accepted. */
    public List<ActiveOffer> listActiveForRider(UUID riderId) {
        return jdbc.sql("""
                SELECT id, order_id FROM offers
                WHERE rider_id = :riderId AND status = 'PENDING' AND expires_at > now()
                ORDER BY created_at""")
                .param("riderId", riderId)
                .query((rs, rowNum) -> new ActiveOffer(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class)))
                .list();
    }

    /** PENDING and not yet expired -> ACCEPTED. The unique index allows one ACCEPTED offer per order. */
    public boolean acceptIfOpen(UUID offerId) {
        return jdbc.sql("UPDATE offers SET status = 'ACCEPTED' WHERE id = :id AND status = 'PENDING' AND expires_at > now()")
                .param("id", offerId)
                .update() == 1;
    }

    public boolean declineIfPending(UUID offerId) {
        return jdbc.sql("UPDATE offers SET status = 'DECLINED' WHERE id = :id AND status = 'PENDING'")
                .param("id", offerId)
                .update() == 1;
    }

    /** An open offer and its deadline (database time), for the timeout sweeper. */
    public record OpenOffer(UUID id, UUID orderId, UUID riderId, OffsetDateTime expiresAt) {
    }

    public Optional<OpenOffer> findOpen(UUID offerId) {
        return jdbc.sql("SELECT id, order_id, rider_id, expires_at FROM offers WHERE id = :id AND status = 'PENDING'")
                .param("id", offerId)
                .query((rs, rowNum) -> new OpenOffer(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class)))
                .optional();
    }

    /** Open offers past their deadline: catches offers whose Redis timer was lost. */
    public List<OpenOffer> findOverdue(int limit) {
        return jdbc.sql("""
                SELECT id, order_id, rider_id, expires_at FROM offers
                WHERE status = 'PENDING' AND expires_at <= now()
                ORDER BY expires_at LIMIT :limit""")
                .param("limit", limit)
                .query((rs, rowNum) -> new OpenOffer(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class)))
                .list();
    }

    /** PENDING -> EXPIRED only once the deadline has passed by the database clock. */
    public boolean expireIfDue(UUID offerId) {
        return jdbc.sql("""
                UPDATE offers SET status = 'EXPIRED'
                WHERE id = :id AND status = 'PENDING' AND expires_at <= now()""")
                .param("id", offerId)
                .update() == 1;
    }

    /** Expires every open offer of an order (order row must be locked). Returns their ids. */
    public List<UUID> expireAllPendingForOrder(UUID orderId) {
        return jdbc.sql("UPDATE offers SET status = 'EXPIRED' WHERE order_id = :orderId AND status = 'PENDING' RETURNING id")
                .param("orderId", orderId)
                .query(UUID.class)
                .list();
    }

    /** Locks one offer row. Call only after the order row is locked. */
    public Optional<String> lockStatus(UUID offerId) {
        return jdbc.sql("SELECT status FROM offers WHERE id = :id FOR UPDATE")
                .param("id", offerId)
                .query(String.class)
                .optional();
    }

    /** PENDING -> EXPIRED only. Returns true if this call expired it. */
    public boolean expireIfPending(UUID offerId) {
        return jdbc.sql("UPDATE offers SET status = 'EXPIRED' WHERE id = :id AND status = 'PENDING'")
                .param("id", offerId)
                .update() == 1;
    }
}
