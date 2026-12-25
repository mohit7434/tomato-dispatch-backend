package com.tomato.dispatch;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Postgres check on Redis candidates: Redis says who is near, Postgres says who may take the order.
 * This is a filter for picking, not the safety guarantee: the offer insert and accept still
 * re-check everything under database constraints.
 */
@Repository
public class RiderEligibilityRepository {

    private final JdbcClient jdbc;

    public RiderEligibilityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Of the given riders, those who are online, have a free slot, have no open offer,
     * and were never offered this order before.
     */
    public Set<UUID> eligible(UUID orderId, Collection<UUID> riderIds) {
        if (riderIds.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(jdbc.sql("""
                SELECT r.id FROM riders r
                WHERE r.id IN (:ids)
                  AND r.status = 'AVAILABLE'
                  AND r.active < r.capacity
                  AND NOT EXISTS (SELECT 1 FROM offers o WHERE o.rider_id = r.id AND o.status = 'PENDING')
                  AND NOT EXISTS (SELECT 1 FROM offers o WHERE o.rider_id = r.id AND o.order_id = :orderId)""")
                .param("ids", riderIds)
                .param("orderId", orderId)
                .query(UUID.class)
                .list());
    }
}
