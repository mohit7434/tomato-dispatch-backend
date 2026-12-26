package com.tomato.tracking;

import com.tomato.order.OrderStatus;
import com.tomato.rider.RedisKeys;
import com.tomato.tracking.OrderTrackingRepository.OrderContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Builds tracking events from real data and publishes them on Redis pub/sub
 * (channel tracking:order:{id}), so every app instance can forward them to its open streams.
 * Publishing never fails the caller: a lost event is replaced by the next ping or status change.
 */
@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private final OrderTrackingRepository orders;
    private final StringRedisTemplate redis;
    private final EtaCalculator eta;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final long etaMinChangeSeconds;

    public TrackingService(OrderTrackingRepository orders, StringRedisTemplate redis, EtaCalculator eta,
                           ObjectMapper mapper, Clock clock,
                           @Value("${tomato.tracking.eta-min-change-seconds:30}") long etaMinChangeSeconds) {
        this.orders = orders;
        this.redis = redis;
        this.eta = eta;
        this.mapper = mapper;
        this.clock = clock;
        this.etaMinChangeSeconds = etaMinChangeSeconds;
    }

    // ---------------- building events ----------------

    /** Full current state of an order (used for the snapshot when a stream opens, and for status events). */
    public Optional<TrackingEvent> currentState(UUID orderId, String type) {
        return orders.find(orderId).map(ctx -> {
            Position pos = ctx.riderId() == null ? null : riderPosition(ctx.riderId());
            OrderStatus status = OrderStatus.valueOf(ctx.status());
            EtaCalculator.Eta e = eta.estimate(new EtaCalculator.Input(
                    status, ctx.riderId() != null, pos == null ? null : pos.point(),
                    ctx.restaurant(), ctx.drop(), ctx.acceptedAt(), ctx.prepMinutes(), clock.instant()));
            return new TrackingEvent(type, orderId, ctx.status(), ctx.riderId(),
                    pos == null ? null : pos.point().lat(), pos == null ? null : pos.point().lng(),
                    pos == null ? null : pos.at(), e.etaSeconds(), e.basis(),
                    status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED, clock.instant());
        });
    }

    /** Who owns the order, for the stream's ownership check in step 7.3. */
    public Optional<UUID> customerOf(UUID orderId) {
        return orders.find(orderId).map(OrderContext::customerId);
    }

    private record Position(GeoPoint point, Instant at) {
    }

    /**
     * The rider's position: live from riders:geo, else the last known one (rider:{id}:last_pos),
     * else null (e.g. an eval rider that never pinged).
     */
    private Position riderPosition(UUID riderId) {
        String last = redis.opsForValue().get(RedisKeys.riderLastPos(riderId));
        Instant lastAt = null;
        GeoPoint lastPoint = null;
        if (last != null) {
            String[] p = last.split(",");
            try {
                lastPoint = new GeoPoint(Double.parseDouble(p[0]), Double.parseDouble(p[1]));
                lastAt = Instant.ofEpochMilli(Long.parseLong(p[2]));
            } catch (RuntimeException ignored) {
                lastPoint = null;
            }
        }
        List<Point> live = redis.opsForGeo().position(RedisKeys.RIDERS_GEO, riderId.toString());
        if (live != null && !live.isEmpty() && live.getFirst() != null) {
            Point pt = live.getFirst();
            return new Position(new GeoPoint(pt.getY(), pt.getX()), lastAt); // Redis Point is (lng, lat)
        }
        return lastPoint == null ? null : new Position(lastPoint, lastAt);
    }

    // ---------------- publishing ----------------

    /** After an order's status (or its rider) changes. Publishes once the transaction commits. */
    public void publishStatusAfterCommit(UUID orderId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publishStatus(orderId);
                }
            });
        } else {
            publishStatus(orderId);
        }
    }

    public void publishStatus(UUID orderId) {
        try {
            currentState(orderId, TrackingEvent.STATUS).ifPresent(event -> {
                publish(event);
                // A status event carries the ETA too, so it becomes the new baseline for the throttle.
                rememberEta(event);
            });
        } catch (RuntimeException e) {
            log.warn("Could not publish status for order {}", orderId, e);
        }
    }

    /** After a rider ping: a location event for each order the rider is carrying. */
    public void publishLocation(UUID riderId, double lat, double lng, long atMillis) {
        try {
            Set<String> active = redis.opsForSet().members(RedisKeys.riderOrders(riderId));
            if (active == null || active.isEmpty()) {
                return;
            }
            Instant at = Instant.ofEpochMilli(atMillis);
            for (String orderId : active) {
                UUID id = UUID.fromString(orderId);
                publish(new TrackingEvent(TrackingEvent.LOCATION, id, null, riderId,
                        lat, lng, at, null, null, false, at));
                publishEtaIfChanged(id);
            }
        } catch (RuntimeException e) {
            log.debug("Could not publish location for rider {}", riderId, e);
        }
    }

    /** Recomputes the ETA after the rider moved and sends an "eta" event only if it changed enough. */
    private void publishEtaIfChanged(UUID orderId) {
        currentState(orderId, TrackingEvent.ETA).ifPresent(event -> {
            if (event.terminal()) {
                return; // the status event already closed the stream
            }
            Object raw = redis.opsForHash().get(RedisKeys.TRACKING_LAST_ETA, orderId.toString());
            Long last = raw == null ? null : Long.valueOf(raw.toString());
            if (EtaThrottle.shouldSend(last, event.etaSeconds(), etaMinChangeSeconds)) {
                publish(event);
                rememberEta(event);
            }
        });
    }

    /** Keeps the last ETA sent per order; forgotten once the order is finished. */
    private void rememberEta(TrackingEvent event) {
        String key = event.orderId().toString();
        if (event.terminal() || event.etaSeconds() == null) {
            redis.opsForHash().delete(RedisKeys.TRACKING_LAST_ETA, key);
        } else {
            redis.opsForHash().put(RedisKeys.TRACKING_LAST_ETA, key, event.etaSeconds().toString());
        }
    }

    private void publish(TrackingEvent event) {
        redis.convertAndSend(RedisKeys.trackingChannel(event.orderId()), mapper.writeValueAsString(event));
    }
}
