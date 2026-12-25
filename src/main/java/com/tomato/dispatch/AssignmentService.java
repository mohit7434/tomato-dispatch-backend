package com.tomato.dispatch;

import com.tomato.rider.RedisKeys;
import com.tomato.rider.RiderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;

/**
 * Cleans up when an order ends (DELIVERED or CANCELLED): open offers expire and the rider's slot
 * is given back. Runs inside the same transaction that changed the order's status. That status
 * change happens exactly once (conditional UPDATE), so the slot can never be given back twice.
 */
@Service
public class AssignmentService {

    private static final Logger log = LoggerFactory.getLogger(AssignmentService.class);

    private final OfferRepository offers;
    private final RiderService riders;
    private final StringRedisTemplate redis;

    public AssignmentService(OfferRepository offers, RiderService riders, StringRedisTemplate redis) {
        this.offers = offers;
        this.riders = riders;
        this.redis = redis;
    }

    /**
     * Call with the order row already locked. Lock order continues: offers, then the rider row.
     *
     * @param riderId the order's assigned rider, or null if none was assigned
     */
    public void onOrderClosed(UUID orderId, UUID riderId) {
        // An order cancelled while an offer was out: that offer is dead.
        List<UUID> expiredOffers = offers.expireAllPendingForOrder(orderId);

        if (riderId != null && !riders.releaseSlot(riderId)) {
            // active was already 0: something else gave the slot back. Never go negative.
            log.warn("Rider {} had no slot to release for order {}", riderId, orderId);
        }

        // Redis bookkeeping only after the commit; Postgres is already correct if it fails.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    if (riderId != null) {
                        redis.opsForSet().remove(RedisKeys.riderOrders(riderId), orderId.toString());
                    }
                    for (UUID offerId : expiredOffers) {
                        redis.opsForZSet().remove(RedisKeys.OFFER_TIMEOUTS, offerId.toString());
                    }
                    redis.opsForZSet().remove(RedisKeys.DISPATCH_RETRY, orderId.toString());
                    redis.opsForHash().delete(RedisKeys.DISPATCH_ATTEMPTS, orderId.toString());
                } catch (RuntimeException e) {
                    log.warn("Redis cleanup after closing order {} failed; Postgres is correct", orderId, e);
                }
            }
        });
    }
}
