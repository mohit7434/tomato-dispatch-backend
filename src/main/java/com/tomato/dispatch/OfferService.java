package com.tomato.dispatch;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.dispatch.OfferRepository.ActiveOffer;
import com.tomato.dispatch.OfferRepository.LockedOffer;
import com.tomato.dispatch.OfferRepository.OfferRef;
import com.tomato.order.OrderDtos.OrderView;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderRepository.OrderRow;
import com.tomato.order.OrderService;
import com.tomato.rider.RedisKeys;
import com.tomato.rider.Rider;
import com.tomato.rider.RiderService;
import com.tomato.tracking.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A rider's answer to an offer. Accept is the moment that must be race-safe:
 * never two riders for one order, never more orders than a rider's capacity,
 * and no accept after the 30 seconds (checked with the database clock, so a late accept
 * fails even if the timeout sweeper hasn't run yet).
 */
@Service
public class OfferService {

    private static final Logger log = LoggerFactory.getLogger(OfferService.class);

    private enum Result { ACCEPTED, EXPIRED, ORDER_GONE, RIDER_OFFLINE, CAPACITY_FULL, NOT_PENDING }

    private final OfferRepository offers;
    private final OrderRepository orders;
    private final OrderService orderService;
    private final RiderService riders;
    private final DispatchQueue queue;
    private final StringRedisTemplate redis;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final TrackingService tracking;

    public OfferService(OfferRepository offers, OrderRepository orders, OrderService orderService,
                        RiderService riders, DispatchQueue queue, StringRedisTemplate redis,
                        TransactionTemplate tx, Clock clock, TrackingService tracking) {
        this.offers = offers;
        this.orders = orders;
        this.orderService = orderService;
        this.riders = riders;
        this.queue = queue;
        this.redis = redis;
        this.tx = tx;
        this.clock = clock;
        this.tracking = tracking;
    }

    public List<ActiveOffer> activeOffers(UUID riderId) {
        return offers.listActiveForRider(riderId);
    }

    public OrderView accept(UUID riderId, UUID offerId) {
        OfferRef ref = ownOffer(riderId, offerId);

        Result result = tx.execute(status -> {
            // Lock order: order row, then offer row, then rider row (same as dispatch).
            OrderRow order = orders.lockOrder(ref.orderId()).orElse(null);
            LockedOffer offer = offers.lockForDecision(offerId).orElseThrow(OfferService::offerNotFound);

            if (!"PENDING".equals(offer.status())) {
                return "EXPIRED".equals(offer.status()) ? Result.EXPIRED : Result.NOT_PENDING;
            }
            if (offer.expired()) {
                // Too late. Expire it here (the sweeper may not have run yet) and move the order on.
                offers.expireIfPending(offerId);
                queue.enqueueAfterCommit(ref.orderId());
                return Result.EXPIRED;
            }
            if (order == null || !"READY".equals(order.status()) || order.riderId() != null) {
                // Cancelled, or somehow assigned already: this offer is dead.
                offers.expireIfPending(offerId);
                return Result.ORDER_GONE;
            }

            Rider rider = riders.lockById(riderId).orElseThrow(OfferService::offerNotFound);
            if (!"AVAILABLE".equals(rider.status())) {
                return Result.RIDER_OFFLINE;
            }
            if (!riders.takeSlot(riderId)) {
                return Result.CAPACITY_FULL;
            }
            if (!offers.acceptIfOpen(offerId) || !orders.assignRider(ref.orderId(), riderId, clock.instant())) {
                // Can't happen while we hold the locks; if it ever does, undo everything.
                throw new IllegalStateException("Offer " + offerId + " changed while locked");
            }
            orders.insertAudit(ref.orderId(), order.status(), order.status(), "RIDER_ASSIGNED",
                    riderId, Role.RIDER.name(), null, clock.instant());
            return Result.ACCEPTED;
        });

        switch (result) {
            case ACCEPTED -> afterAccept(riderId, offerId, ref.orderId());
            case EXPIRED -> {
                removeTimer(offerId);
                throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED",
                        "The 30 seconds to accept this offer have passed");
            }
            case ORDER_GONE -> {
                removeTimer(offerId);
                throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_AVAILABLE",
                        "This order is no longer waiting for a rider");
            }
            case RIDER_OFFLINE -> throw new ApiException(HttpStatus.CONFLICT, "RIDER_OFFLINE",
                    "You are offline; send a location ping to go online first");
            case CAPACITY_FULL -> throw new ApiException(HttpStatus.CONFLICT, "CAPACITY_FULL",
                    "You are already carrying as many orders as you can");
            case NOT_PENDING -> throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_PENDING",
                    "This offer was already answered");
        }
        return orderService.get(ref.orderId(), riderId, Role.RIDER);
    }

    public record DeclineResult(UUID offerId, String status) {
    }

    public DeclineResult decline(UUID riderId, UUID offerId) {
        OfferRef ref = ownOffer(riderId, offerId);
        boolean declined = Boolean.TRUE.equals(tx.execute(status -> {
            orders.lockOrder(ref.orderId());
            LockedOffer offer = offers.lockForDecision(offerId).orElseThrow(OfferService::offerNotFound);
            if (!"PENDING".equals(offer.status()) || !offers.declineIfPending(offerId)) {
                return false;
            }
            // Next rider, straight away instead of after 30 seconds.
            queue.enqueueAfterCommit(ref.orderId());
            return true;
        }));
        if (!declined) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_PENDING", "This offer was already answered or expired");
        }
        removeTimer(offerId);
        return new DeclineResult(offerId, "DECLINED");
    }

    /** Redis bookkeeping after commit. Postgres already holds the truth if any of this fails. */
    private void afterAccept(UUID riderId, UUID offerId, UUID orderId) {
        // Live tracking: the customer now sees their rider and an ETA.
        tracking.publishStatus(orderId);
        try {
            removeTimer(offerId);
            redis.opsForSet().add(RedisKeys.riderOrders(riderId), orderId.toString());
            redis.opsForZSet().remove(RedisKeys.DISPATCH_RETRY, orderId.toString());
            redis.opsForHash().delete(RedisKeys.DISPATCH_ATTEMPTS, orderId.toString());
        } catch (RuntimeException e) {
            log.warn("Redis bookkeeping after accepting offer {} failed; Postgres is correct", offerId, e);
        }
    }

    private void removeTimer(UUID offerId) {
        try {
            redis.opsForZSet().remove(RedisKeys.OFFER_TIMEOUTS, offerId.toString());
        } catch (RuntimeException e) {
            log.debug("Could not remove timer for offer {}", offerId, e);
        }
    }

    /** 404 for an offer that doesn't exist or belongs to another rider, so offers can't be probed. */
    private OfferRef ownOffer(UUID riderId, UUID offerId) {
        OfferRef ref = offers.findRef(offerId).orElseThrow(OfferService::offerNotFound);
        if (!ref.riderId().equals(riderId)) {
            throw offerNotFound();
        }
        return ref;
    }

    private static ApiException offerNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found");
    }
}
