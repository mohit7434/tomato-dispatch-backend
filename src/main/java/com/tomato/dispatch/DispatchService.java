package com.tomato.dispatch;

import com.tomato.dispatch.OfferRepository.CreatedOffer;
import com.tomato.dispatch.RiderCandidateService.Candidate;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderRepository.OrderRow;
import com.tomato.restaurant.Restaurant;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.RedisKeys;
import com.tomato.rider.Rider;
import com.tomato.rider.RiderService;
import com.tomato.surge.SurgeService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Turns one dispatch job into one offer: nearest eligible rider first, 30 seconds to accept.
 * Runs only on the background worker, never inside an HTTP request.
 *
 * <p>Race safety lives in Postgres: the partial unique indexes allow one open offer per order and
 * per rider, and one offer per (order, rider). Two workers racing for the same order or rider
 * can't both succeed; the loser moves on.
 */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    enum Outcome { OFFER_SENT, NOTHING_TO_DO, NO_RIDER }

    private final OrderRepository orders;
    private final RestaurantService restaurants;
    private final RiderService riders;
    private final OfferRepository offers;
    private final RiderCandidateService candidates;
    private final SurgeService surge;
    private final StringRedisTemplate redis;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final int offerTtlSeconds;
    private final long retryBaseMs;
    private final long retryMaxMs;

    public DispatchService(OrderRepository orders, RestaurantService restaurants, RiderService riders,
                           OfferRepository offers, RiderCandidateService candidates, SurgeService surge,
                           StringRedisTemplate redis,
                           TransactionTemplate tx, Clock clock,
                           @Value("${tomato.dispatch.offer-ttl-seconds:30}") int offerTtlSeconds,
                           @Value("${tomato.dispatch.retry-base-ms:5000}") long retryBaseMs,
                           @Value("${tomato.dispatch.retry-max-ms:30000}") long retryMaxMs) {
        this.orders = orders;
        this.restaurants = restaurants;
        this.riders = riders;
        this.offers = offers;
        this.candidates = candidates;
        this.surge = surge;
        this.redis = redis;
        this.tx = tx;
        this.clock = clock;
        this.offerTtlSeconds = offerTtlSeconds;
        this.retryBaseMs = retryBaseMs;
        this.retryMaxMs = retryMaxMs;
    }

    Outcome dispatch(UUID orderId) {
        OrderRow order = orders.findOrder(orderId).orElse(null);
        if (order == null || !needsRider(order) || offers.hasPending(orderId)) {
            return Outcome.NOTHING_TO_DO; // stale or duplicate job
        }
        Restaurant restaurant = restaurants.findById(order.restaurantId()).orElse(null);
        if (restaurant == null) {
            return Outcome.NOTHING_TO_DO;
        }

        // Surge: a busy area starts the search wider (brief bonus). Never changes the price.
        double startKm = surge.startRadiusKm(restaurant.lat(), restaurant.lng());
        List<Candidate> list = candidates.find(orderId, restaurant.lat(), restaurant.lng(), startKm);
        for (Candidate candidate : list) {
            switch (tryOffer(orderId, candidate.riderId())) {
                case SENT -> {
                    redis.opsForHash().delete(RedisKeys.DISPATCH_ATTEMPTS, orderId.toString());
                    return Outcome.OFFER_SENT;
                }
                case ORDER_TAKEN -> {
                    return Outcome.NOTHING_TO_DO; // another worker already offered it, or it moved on
                }
                case RIDER_TAKEN -> {
                    // this rider was grabbed by another order a moment ago; try the next one
                }
            }
        }
        scheduleRetry(orderId);
        return Outcome.NO_RIDER;
    }

    private enum Attempt { SENT, ORDER_TAKEN, RIDER_TAKEN }

    /**
     * One transaction. Lock order: order row, then the new offer row (insert), then the rider row,
     * the same order accept uses, so the two can never deadlock.
     */
    private Attempt tryOffer(UUID orderId, UUID riderId) {
        CreatedOffer created;
        try {
            created = tx.execute(status -> {
                OrderRow locked = orders.lockOrder(orderId).orElse(null);
                if (locked == null || !needsRider(locked)) {
                    throw new Skip(Attempt.ORDER_TAKEN);
                }
                CreatedOffer offer = offers.insertPending(orderId, riderId, offerTtlSeconds);
                Rider rider = riders.lockById(riderId).orElse(null);
                if (rider == null || !"AVAILABLE".equals(rider.status()) || rider.active() >= rider.capacity()) {
                    throw new Skip(Attempt.RIDER_TAKEN); // rolls back the insert
                }
                Instant now = clock.instant();
                orders.insertAudit(orderId, locked.status(), locked.status(), "OFFER_SENT",
                        riderId, "SYSTEM", null, now);
                return offer;
            });
        } catch (Skip skip) {
            return skip.attempt;
        } catch (DuplicateKeyException e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("uq_offers_one_pending_per_order")) {
                return Attempt.ORDER_TAKEN;
            }
            // uq_offers_one_pending_per_rider or uq_offers_order_rider: this rider can't take it now.
            return Attempt.RIDER_TAKEN;
        }

        // The 30-second timer. If this write is lost, the reconciler (step 6.3) still expires
        // the offer from Postgres, because expires_at is the real deadline.
        try {
            redis.opsForZSet().add(RedisKeys.OFFER_TIMEOUTS, created.id().toString(),
                    created.expiresAt().toInstant().toEpochMilli());
        } catch (RuntimeException e) {
            log.warn("Could not set timer for offer {}; the reconciler will expire it", created.id(), e);
        }
        log.debug("Offered order {} to rider {} (offer {})", orderId, riderId, created.id());
        return Attempt.SENT;
    }

    /** No free rider nearby: try again later, waiting longer each time, capped. */
    private void scheduleRetry(UUID orderId) {
        try {
            Long attempts = redis.opsForHash().increment(RedisKeys.DISPATCH_ATTEMPTS, orderId.toString(), 1);
            long delay = Math.min(retryBaseMs * Math.max(1, attempts == null ? 1 : attempts), retryMaxMs);
            redis.opsForZSet().add(RedisKeys.DISPATCH_RETRY, orderId.toString(), clock.millis() + delay);
        } catch (RuntimeException e) {
            log.warn("Could not schedule dispatch retry for order {}; the reconciler will retry", orderId, e);
        }
    }

    private static boolean needsRider(OrderRow o) {
        return "READY".equals(o.status()) && o.riderId() == null;
    }

    /** Ends the transaction early (rolling it back) with a reason. */
    private static final class Skip extends RuntimeException {
        private final Attempt attempt;

        Skip(Attempt attempt) {
            super(null, null, false, false);
            this.attempt = attempt;
        }
    }
}
