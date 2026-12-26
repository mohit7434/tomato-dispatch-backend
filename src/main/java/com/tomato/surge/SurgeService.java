package com.tomato.surge;

import com.tomato.rider.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Every 30 s: demand vs supply per geohash cell (precision 5, about 5 x 5 km).
 * <ul>
 *   <li>Demand: orders that need or will soon need a rider (READY with no rider, and ACCEPTED),
 *       counted at the restaurant's cell.</li>
 *   <li>Supply: riders who are online (still in riders:geo) and have a free slot (active &lt; capacity),
 *       counted at their current position.</li>
 * </ul>
 * Results go to Redis (surge:cells) with a short expiry, so a stopped job can't leave stale surge.
 */
@Service
@EnableConfigurationProperties(SurgeProperties.class)
public class SurgeService {

    private static final Logger log = LoggerFactory.getLogger(SurgeService.class);

    public record Cell(String cell, SurgeLevel level, int demand, int supply, Double ratio,
                       double centerLat, double centerLng, Instant computedAt) {
    }

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final SurgeProperties props;
    private final Clock clock;

    public SurgeService(JdbcClient jdbc, StringRedisTemplate redis, SurgeProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${tomato.surge.interval-ms:30000}")
    public void recompute() {
        if (!props.enabled()) {
            return;
        }
        try {
            Map<String, int[]> cells = new HashMap<>(); // cell -> {demand, supply}

            for (double[] r : demandByRestaurant()) {
                cell(cells, r[0], r[1])[0] += (int) r[2];
            }
            for (Point p : freeRiderPositions()) {
                cell(cells, p.getY(), p.getX())[1]++; // Redis Point is (lng, lat)
            }

            long now = clock.millis();
            Map<String, String> encoded = new HashMap<>();
            int busy = 0;
            for (var e : cells.entrySet()) {
                int demand = e.getValue()[0];
                int supply = e.getValue()[1];
                SurgeLevel level = SurgeLevel.of(demand, supply, props);
                if (level != SurgeLevel.NORMAL) {
                    busy++;
                }
                encoded.put(e.getKey(), level + "|" + demand + "|" + supply + "|" + now);
            }
            publish(encoded);
            if (busy > 0) {
                log.info("Surge: {} busy cell(s) out of {}", busy, cells.size());
            }
        } catch (RuntimeException e) {
            log.warn("Surge recompute failed; keeping the last result until it expires", e);
        }
    }

    /** The level for a point, NORMAL if surge is off, unknown, or Redis fails. */
    public SurgeLevel levelAt(double lat, double lng) {
        if (!props.enabled()) {
            return SurgeLevel.NORMAL;
        }
        try {
            Object raw = redis.opsForHash().get(RedisKeys.SURGE_CELLS, Geohash.encode(lat, lng, props.precision()));
            return raw == null ? SurgeLevel.NORMAL : SurgeLevel.valueOf(raw.toString().split("\\|")[0]);
        } catch (RuntimeException e) {
            return SurgeLevel.NORMAL;
        }
    }

    /** The radius dispatch should start at for a pickup point: 0 means "use the normal radii from the start". */
    public double startRadiusKm(double lat, double lng) {
        return switch (levelAt(lat, lng)) {
            case NORMAL -> 0;
            case HIGH -> props.highStartKm();
            case SEVERE -> props.severeStartKm();
        };
    }

    /** Ops view: every cell with demand or supply, busiest first. */
    public List<Cell> cells() {
        Map<Object, Object> raw = redis.opsForHash().entries(RedisKeys.SURGE_CELLS);
        List<Cell> out = new ArrayList<>();
        for (var e : raw.entrySet()) {
            String[] v = e.getValue().toString().split("\\|");
            int demand = Integer.parseInt(v[1]);
            int supply = Integer.parseInt(v[2]);
            double[] c = Geohash.center(e.getKey().toString());
            out.add(new Cell(e.getKey().toString(), SurgeLevel.valueOf(v[0]), demand, supply,
                    supply == 0 ? null : Math.round(100.0 * demand / supply) / 100.0,
                    c[0], c[1], Instant.ofEpochMilli(Long.parseLong(v[3]))));
        }
        out.sort(Comparator.comparing(Cell::level).reversed().thenComparing(Cell::demand, Comparator.reverseOrder()));
        return out;
    }

    // ---------------- inputs ----------------

    /** {lat, lng, count} per restaurant with waiting or soon-waiting orders. */
    private List<double[]> demandByRestaurant() {
        return jdbc.sql("""
                SELECT r.lat, r.lng, count(*) AS n
                FROM orders o JOIN restaurants r ON r.id = o.restaurant_id
                WHERE (o.status = 'READY' AND o.rider_id IS NULL) OR o.status = 'ACCEPTED'
                GROUP BY r.id, r.lat, r.lng""")
                .query((rs, n) -> new double[]{rs.getDouble("lat"), rs.getDouble("lng"), rs.getLong("n")})
                .list();
    }

    /** Positions of riders who are online (in riders:geo) and have a free slot. */
    private List<Point> freeRiderPositions() {
        List<UUID> free = jdbc.sql("SELECT id FROM riders WHERE status = 'AVAILABLE' AND active < capacity")
                .query(UUID.class).list();
        if (free.isEmpty()) {
            return List.of();
        }
        List<Point> positions = redis.opsForGeo().position(RedisKeys.RIDERS_GEO,
                free.stream().map(UUID::toString).toArray(String[]::new));
        return positions == null ? List.of() : positions.stream().filter(p -> p != null).toList();
    }

    private int[] cell(Map<String, int[]> cells, double lat, double lng) {
        return cells.computeIfAbsent(Geohash.encode(lat, lng, props.precision()), k -> new int[2]);
    }

    /** Swaps the whole result in at once, with an expiry of 3 intervals. */
    private void publish(Map<String, String> encoded) {
        Duration ttl = Duration.ofMillis(props.intervalMs() * 3);
        if (encoded.isEmpty()) {
            redis.delete(RedisKeys.SURGE_CELLS);
            return;
        }
        String temp = RedisKeys.SURGE_CELLS + ":next";
        redis.delete(temp);
        redis.opsForHash().putAll(temp, encoded);
        redis.rename(temp, RedisKeys.SURGE_CELLS);
        redis.expire(RedisKeys.SURGE_CELLS, ttl);
    }
}
