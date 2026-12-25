package com.tomato.rider;

import com.tomato.tracking.TrackingService;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

/**
 * Stores rider pings. A ping is one Redis round trip (pipeline): GEOADD position, ZADD heartbeat,
 * SET last known position. Postgres is touched only by a cheap conditional update that brings an
 * OFFLINE rider online; for an online rider it matches no row and changes nothing.
 */
@Service
public class RiderLocationService {

    /** Long enough to show a last position after the rider goes offline. */
    private static final Duration LAST_POS_TTL = Duration.ofHours(24);

    private final StringRedisTemplate redis;
    private final RiderService riders;
    private final Clock clock;
    private final TrackingService tracking;

    public RiderLocationService(StringRedisTemplate redis, RiderService riders, Clock clock,
                                TrackingService tracking) {
        this.redis = redis;
        this.riders = riders;
        this.clock = clock;
        this.tracking = tracking;
    }

    public void recordPing(UUID riderId, double lat, double lng) {
        long nowMs = clock.millis();
        String member = riderId.toString();
        byte[] memberBytes = bytes(member);
        byte[] lastPos = bytes(lat + "," + lng + "," + nowMs);

        redis.executePipelined((RedisCallback<Object>) (RedisConnection c) -> {
            // Redis GEO takes (longitude, latitude).
            c.geoCommands().geoAdd(bytes(RedisKeys.RIDERS_GEO), new Point(lng, lat), memberBytes);
            c.zSetCommands().zAdd(bytes(RedisKeys.RIDERS_HEARTBEAT), nowMs, memberBytes);
            c.stringCommands().setEx(bytes(RedisKeys.riderLastPos(riderId)), LAST_POS_TTL.toSeconds(), lastPos);
            return null;
        });

        // Bring an OFFLINE rider online. Runs every ping on purpose: if an offline sweep raced with
        // this ping, the next ping heals it. It never touches an online rider's row.
        riders.markOnlineIfOffline(riderId);

        // Live tracking: customers of the orders this rider carries see them move.
        tracking.publishLocation(riderId, lat, lng, nowMs);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
