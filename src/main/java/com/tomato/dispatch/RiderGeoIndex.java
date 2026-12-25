package com.tomato.dispatch;

import com.tomato.rider.RedisKeys;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/** Nearest online riders from Redis GEO (GEOSEARCH ... BYRADIUS ... ASC WITHDIST COUNT n). */
@Component
public class RiderGeoIndex {

    public record Nearby(UUID riderId, double distanceKm) {
    }

    private final StringRedisTemplate redis;

    public RiderGeoIndex(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Riders within radiusKm of the point, nearest first, at most limit. */
    public List<Nearby> within(double lat, double lng, double radiusKm, int limit) {
        GeoResults<GeoLocation<String>> results = redis.opsForGeo().search(
                RedisKeys.RIDERS_GEO,
                GeoReference.fromCoordinate(lng, lat),      // Redis GEO is (longitude, latitude)
                new Distance(radiusKm, Metrics.KILOMETERS),
                GeoSearchCommandArgs.newGeoSearchArgs().includeDistance().sortAscending().limit(limit));
        if (results == null) {
            return List.of();
        }
        return results.getContent().stream()
                .map(r -> toNearby(r.getContent().getName(), r.getDistance().getValue()))
                .filter(n -> n != null)
                .toList();
    }

    private static Nearby toNearby(String member, double km) {
        try {
            return new Nearby(UUID.fromString(member), km);
        } catch (IllegalArgumentException e) {
            return null; // ignore anything in the set that isn't a rider id
        }
    }
}
