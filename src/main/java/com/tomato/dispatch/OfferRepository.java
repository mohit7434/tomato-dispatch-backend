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
