package com.tomato.dispatch;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Offer rows. Dispatch (step 6) adds creation and acceptance; this holds what the sweepers need. */
@Repository
public class OfferRepository {

    private final JdbcClient jdbc;

    public OfferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record PendingOffer(UUID id, UUID orderId) {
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
