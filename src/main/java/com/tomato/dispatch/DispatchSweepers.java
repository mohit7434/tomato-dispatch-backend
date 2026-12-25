package com.tomato.dispatch;

import com.tomato.dispatch.OfferRepository.OpenOffer;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderRepository.OrderRow;
import com.tomato.rider.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Background jobs that keep dispatch moving:
 * <ul>
 *   <li>Timeout sweeper (every 1 s): offers not accepted within 30 s expire, and the order goes to the next rider.</li>
 *   <li>Retry sweeper (every 1 s): orders that found no free rider are tried again when their back-off is due.</li>
 *   <li>Reconciler (every 10 s): the safety net. Expires overdue offers whose Redis timer was lost, and
 *       re-queues READY orders that have no rider and no open offer (lost job, Redis restart, crash).</li>
 * </ul>
 * Each Redis entry is claimed with ZREM, so with several app instances only one handles it.
 * Every Postgres change is conditional, so running a job twice is harmless.
 */
@Component
public class DispatchSweepers {

    private static final Logger log = LoggerFactory.getLogger(DispatchSweepers.class);
    private static final int BATCH = 500;

    private final StringRedisTemplate redis;
    private final OfferRepository offers;
    private final OrderRepository orders;
    private final DispatchQueue queue;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final int graceSeconds;

    public DispatchSweepers(StringRedisTemplate redis, OfferRepository offers, OrderRepository orders,
                            DispatchQueue queue, TransactionTemplate tx, Clock clock,
                            @Value("${tomato.dispatch.reconcile-grace-seconds:5}") int graceSeconds) {
        this.redis = redis;
        this.offers = offers;
        this.orders = orders;
        this.queue = queue;
        this.tx = tx;
        this.clock = clock;
        this.graceSeconds = graceSeconds;
    }

    // ---------------- 30-second offer timeouts ----------------

    @Scheduled(fixedDelayString = "${tomato.dispatch.timeout-sweep-ms:1000}")
    public void sweepOfferTimeouts() {
        try {
            Set<String> due = redis.opsForZSet().rangeByScore(RedisKeys.OFFER_TIMEOUTS,
                    Double.NEGATIVE_INFINITY, clock.millis(), 0, BATCH);
            if (due == null) {
                return;
            }
            int expired = 0;
            for (String member : due) {
                // Claim: only the instance whose ZREM removes the entry handles it.
                Long removed = redis.opsForZSet().remove(RedisKeys.OFFER_TIMEOUTS, member);
                if (removed == null || removed == 0) {
                    continue;
                }
                try {
                    if (expireOne(UUID.fromString(member))) {
                        expired++;
                    }
                } catch (RuntimeException e) {
                    // Put the timer back so the next run retries it.
                    redis.opsForZSet().add(RedisKeys.OFFER_TIMEOUTS, member, clock.millis());
                    log.warn("Could not expire offer {}; will retry", member, e);
                }
            }
            if (expired > 0) {
                log.info("Timeout sweeper expired {} offer(s)", expired);
            }
        } catch (RuntimeException e) {
            log.warn("Offer timeout sweep failed; will retry next run", e);
        }
    }

    /**
     * Expires one offer if, by the database clock, its deadline has passed and it is still open.
     * If the app clock ran ahead of the database clock, the timer is put back for the real deadline.
     * Returns true if this call expired the offer.
     */
    private boolean expireOne(UUID offerId) {
        OpenOffer open = offers.findOpen(offerId).orElse(null);
        if (open == null) {
            return false; // already accepted, declined or expired
        }
        Boolean expired = tx.execute(status -> {
            // Lock order: order row, then offer row.
            OrderRow order = orders.lockOrder(open.orderId()).orElse(null);
            offers.lockStatus(offerId);
            if (!offers.expireIfDue(offerId)) {
                return false;
            }
            if (order != null) {
                orders.insertAudit(open.orderId(), order.status(), order.status(), "OFFER_EXPIRED",
                        open.riderId(), "SYSTEM", null, clock.instant());
            }
            // The order moves on to the next rider once this commits.
            queue.enqueueAfterCommit(open.orderId());
            return true;
        });
        if (!Boolean.TRUE.equals(expired) && offers.findOpen(offerId).isPresent()) {
            // Not due yet by the database clock: re-arm the timer at the real deadline.
            redis.opsForZSet().add(RedisKeys.OFFER_TIMEOUTS, offerId.toString(),
                    open.expiresAt().toInstant().toEpochMilli());
        }
        return Boolean.TRUE.equals(expired);
    }

    // ---------------- no-rider retries ----------------

    @Scheduled(fixedDelayString = "${tomato.dispatch.retry-sweep-ms:1000}")
    public void sweepRetries() {
        try {
            Set<String> due = redis.opsForZSet().rangeByScore(RedisKeys.DISPATCH_RETRY,
                    Double.NEGATIVE_INFINITY, clock.millis(), 0, BATCH);
            if (due == null) {
                return;
            }
            for (String member : due) {
                Long removed = redis.opsForZSet().remove(RedisKeys.DISPATCH_RETRY, member);
                if (removed != null && removed > 0) {
                    queue.enqueue(UUID.fromString(member));
                }
            }
        } catch (RuntimeException e) {
            log.warn("Dispatch retry sweep failed; will retry next run", e);
        }
    }

    // ---------------- safety net ----------------

    @Scheduled(fixedDelayString = "${tomato.dispatch.reconcile-ms:10000}")
    public void reconcile() {
        try {
            int expired = 0;
            for (OpenOffer overdue : offers.findOverdue(BATCH)) {
                redis.opsForZSet().remove(RedisKeys.OFFER_TIMEOUTS, overdue.id().toString());
                if (expireOne(overdue.id())) {
                    expired++;
                }
            }

            int requeued = 0;
            long now = clock.millis();
            List<UUID> stuck = orders.findStuckReady(graceSeconds, BATCH);
            for (UUID orderId : stuck) {
                // Respect the back-off: an order already scheduled for a later retry is left alone.
                Double retryAt = redis.opsForZSet().score(RedisKeys.DISPATCH_RETRY, orderId.toString());
                if (retryAt != null && retryAt > now) {
                    continue;
                }
                queue.enqueue(orderId);
                requeued++;
            }

            // Redis may have restarted: make sure every in-progress delivery is in its rider's set.
            // (Adds only; finished orders are removed when they finish.)
            for (OrderRepository.Assignment a : orders.listActiveAssignments(10_000)) {
                redis.opsForSet().add(RedisKeys.riderOrders(a.riderId()), a.orderId().toString());
            }

            if (expired > 0 || requeued > 0) {
                log.info("Reconciler expired {} overdue offer(s) and re-queued {} stuck order(s)", expired, requeued);
            }
        } catch (RuntimeException e) {
            log.warn("Dispatch reconcile failed; will retry next run", e);
        }
    }
}
