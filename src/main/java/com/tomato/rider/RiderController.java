package com.tomato.rider;

import com.tomato.common.error.ApiException;
import com.tomato.rider.RiderService.RiderProfile;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.tomato.order.OrderRepository;
import com.tomato.order.OrderRepository.RiderDelivery;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderController {

    private final RiderLocationService locations;
    private final RiderPresenceService presence;
    private final RiderService riders;
    private final StringRedisTemplate redis;
    private final OrderRepository orders;

    public RiderController(RiderLocationService locations, RiderPresenceService presence,
                           RiderService riders, StringRedisTemplate redis, OrderRepository orders) {
        this.locations = locations;
        this.presence = presence;
        this.riders = riders;
        this.redis = redis;
        this.orders = orders;
    }

    public record LocationPing(
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {
    }

    public record LastPosition(double lat, double lng, Instant at) {
    }

    /** last_position is null if the rider has never pinged (e.g. eval-seeded riders). */
    public record RiderView(UUID id, String email, String status, int capacity, int active,
                            LastPosition lastPosition) {
    }

    /** PDF contract: a ping every 5 seconds. Stored in Redis and acknowledged with 202. */
    @PostMapping("/{id}/location")
    public ResponseEntity<Void> location(Authentication auth, @PathVariable UUID id,
                                         @Valid @RequestBody LocationPing ping) {
        requireSelf(auth, id);
        locations.recordPing(id, ping.lat(), ping.lng());
        return ResponseEntity.accepted().build();
    }

    @GetMapping("/me")
    public RiderView me(Authentication auth) {
        return view(callerId(auth));
    }

    /**
     * Deliveries in progress (assigned, not yet delivered): where to pick up and where to drop off.
     * No customer name, phone or email: the rider only needs the location.
     */
    @GetMapping("/me/orders")
    public List<RiderDelivery> myOrders(Authentication auth) {
        return orders.listActiveForRider(callerId(auth));
    }

    /** End a shift. 409 while carrying orders. Stop sending pings afterwards; a ping brings you back online. */
    @PostMapping("/me/offline")
    public RiderView goOffline(Authentication auth) {
        UUID id = callerId(auth);
        presence.goOfflineVoluntarily(id);
        return view(id);
    }

    private RiderView view(UUID id) {
        RiderProfile p = riders.findProfile(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found"));
        return new RiderView(p.id(), p.email(), p.status(), p.capacity(), p.active(), lastPosition(id));
    }

    /** Reads rider:{id}:last_pos ("lat,lng,epochMillis"). Null if missing or unreadable. */
    private LastPosition lastPosition(UUID id) {
        String raw = redis.opsForValue().get(RedisKeys.riderLastPos(id));
        if (raw == null) {
            return null;
        }
        String[] parts = raw.split(",");
        try {
            return new LastPosition(Double.parseDouble(parts[0]), Double.parseDouble(parts[1]),
                    Instant.ofEpochMilli(Long.parseLong(parts[2])));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static UUID callerId(Authentication auth) {
        return UUID.fromString(auth.getName());
    }

    /** A rider can only act as themself: {id} in the path must be the rider in the token. */
    static void requireSelf(Authentication auth, UUID id) {
        if (!id.toString().equals(auth.getName())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You can only act as yourself");
        }
    }
}
