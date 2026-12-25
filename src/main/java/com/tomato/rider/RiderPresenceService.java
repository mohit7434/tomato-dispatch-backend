package com.tomato.rider;

import com.tomato.common.error.ApiException;
import com.tomato.dispatch.DispatchQueue;
import com.tomato.dispatch.OfferRepository;
import com.tomato.dispatch.OfferRepository.PendingOffer;
import com.tomato.order.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Offline detection (PDF M3: riders silent for 60 seconds go offline).
 *
 * <p>Race safety:
 * <ul>
 *   <li>Redis check-and-remove is one atomic script, so a ping can't be lost between "is it old?"
 *       and "remove it", and only one app instance handles each rider.</li>
 *   <li>Postgres only moves AVAILABLE -> OFFLINE. If the rider pinged while we were working,
 *       we put them back online; the next ping would heal it anyway.</li>
 *   <li>Pending offers are read unlocked, then each is expired with locks in order -> offer order.</li>
 *   <li>Assigned orders are kept: a rider who lost signal mid-delivery still owns their deliveries.</li>
 * </ul>
 */
@Service
public class RiderPresenceService {

    private static final Logger log = LoggerFactory.getLogger(RiderPresenceService.class);
    private static final int BATCH = 500;
    /** Upper bound per run, so a stuck entry can never make one run loop forever. */
    private static final int MAX_BATCHES_PER_RUN = 20;

    /** KEYS[1] heartbeat, KEYS[2] geo; ARGV[1] rider id, ARGV[2] cutoff millis. Returns 1 if removed. */
    private static final DefaultRedisScript<Long> REMOVE_IF_STALE = new DefaultRedisScript<>("""
            local s = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if s and tonumber(s) <= tonumber(ARGV[2]) then
              redis.call('ZREM', KEYS[1], ARGV[1])
              redis.call('ZREM', KEYS[2], ARGV[1])
              return 1
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RiderService riders;
    private final OfferRepository offers;
    private final OrderRepository orders;
    private final DispatchQueue dispatchQueue;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final long offlineAfterMs;

    public RiderPresenceService(StringRedisTemplate redis, RiderService riders, OfferRepository offers,
                                OrderRepository orders, DispatchQueue dispatchQueue, TransactionTemplate tx, Clock clock,
                                @Value("${tomato.riders.offline-after-ms:60000}") long offlineAfterMs) {
        this.redis = redis;
        this.riders = riders;
        this.offers = offers;
        this.orders = orders;
        this.dispatchQueue = dispatchQueue;
        this.tx = tx;
        this.clock = clock;
        this.offlineAfterMs = offlineAfterMs;
    }

    @Scheduled(fixedDelayString = "${tomato.riders.sweep-interval-ms:5000}")
    public void sweepSilentRiders() {
        try {
            int count = 0;
            long cutoff = clock.millis() - offlineAfterMs;
            Set<String> stale;
            int batches = 0;
            do {
                stale = redis.opsForZSet().rangeByScore(RedisKeys.RIDERS_HEARTBEAT, Double.NEGATIVE_INFINITY, cutoff, 0, BATCH);
                if (stale == null) {
                    break;
                }
                for (String member : stale) {
                    if (!claim(member, cutoff)) {
                        continue;
                    }
                    try {
                        goOffline(UUID.fromString(member));
                        count++;
                    } catch (RuntimeException e) {
                        // Put the stale heartbeat back so the next run retries this rider,
                        // instead of leaving them AVAILABLE in Postgres with no heartbeat.
                        redis.opsForZSet().addIfAbsent(RedisKeys.RIDERS_HEARTBEAT, member, cutoff);
                        log.warn("Could not take rider {} offline; will retry", member, e);
                    }
                }
            } while (stale.size() == BATCH && ++batches < MAX_BATCHES_PER_RUN);
            if (count > 0) {
                log.info("Offline sweeper took {} silent rider(s) offline", count);
            }
        } catch (RuntimeException e) {
            // Never let one bad run stop the schedule; the next run retries.
            log.warn("Offline sweep failed; will retry next run", e);
        }
    }

    /** Atomically removes the rider from Redis only if their last ping is still older than the cutoff. */
    private boolean claim(String member, long cutoff) {
        Long removed = redis.execute(REMOVE_IF_STALE,
                List.of(RedisKeys.RIDERS_HEARTBEAT, RedisKeys.RIDERS_GEO), member, String.valueOf(cutoff));
        return removed != null && removed == 1L;
    }

    /**
     * Takes a rider offline in Postgres and expires their open offers. Their Redis entries are
     * already removed by the caller. rider:{id}:last_pos is kept so tracking can still show it.
     * Reused by POST /api/riders/me/offline (step 5.4).
     */
    public void goOffline(UUID riderId) {
        riders.markOfflineIfAvailable(riderId);

        // The rider may have pinged while we worked: if they are back in the heartbeat set, undo.
        if (redis.opsForZSet().score(RedisKeys.RIDERS_HEARTBEAT, riderId.toString()) != null) {
            riders.markOnlineIfOffline(riderId);
            return;
        }

        expirePendingOffers(riderId);
    }

    /**
     * POST /api/riders/me/offline: the rider ends their shift on purpose.
     * Refused with 409 while they still carry orders. Going offline means the app stops pinging;
     * a later ping brings the rider back online.
     */
    public void goOfflineVoluntarily(UUID riderId) {
        Rider rider = riders.findById(riderId).orElseThrow(RiderPresenceService::riderNotFound);
        if (rider.active() > 0) {
            throw hasActiveOrders();
        }

        // Redis first, then Postgres: if a ping lands in between, Postgres ends OFFLINE with a fresh
        // heartbeat, and that ping's successor brings the rider back online (self-healing).
        redis.opsForZSet().remove(RedisKeys.RIDERS_HEARTBEAT, riderId.toString());
        redis.opsForZSet().remove(RedisKeys.RIDERS_GEO, riderId.toString());

        tx.executeWithoutResult(status -> {
            Rider locked = riders.lockById(riderId).orElseThrow(RiderPresenceService::riderNotFound);
            if (locked.active() > 0) {
                // An offer was accepted at the same moment. The rider still delivers it; their
                // next ping puts them back in Redis.
                throw hasActiveOrders();
            }
            riders.markOfflineIfAvailable(riderId);
        });

        expirePendingOffers(riderId);
    }

    /** Reads open offers unlocked, then expires each one locking order -> offer. */
    private void expirePendingOffers(UUID riderId) {
        for (PendingOffer offer : offers.findPendingByRider(riderId)) {
            tx.executeWithoutResult(status -> {
                orders.lockOrder(offer.orderId());
                offers.lockStatus(offer.id());
                if (offers.expireIfPending(offer.id())) {
                    // The order moves on to the next rider, once this commits.
                    dispatchQueue.enqueueAfterCommit(offer.orderId());
                }
            });
        }
    }

    private static ApiException riderNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found");
    }

    private static ApiException hasActiveOrders() {
        return new ApiException(HttpStatus.CONFLICT, "RIDER_HAS_ACTIVE_ORDERS",
                "Finish your active deliveries before going offline");
    }
}
