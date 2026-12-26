package com.tomato.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserService;
import com.tomato.customer.CustomerAddressService;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.RiderService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Seeds synthetic actors for graders and the simulator. Only exists when tomato.eval.enabled=true.
 */
@Service
@ConditionalOnProperty(prefix = "tomato.eval", name = "enabled", havingValue = "true")
public class EvalService {

    static final String RIDER_GEO_KEY = "riders:geo";
    static final String RIDER_HEARTBEAT_KEY = "riders:heartbeat";

    private final UserService users;
    private final RestaurantService restaurants;
    private final RiderService riders;
    private final CustomerAddressService customers;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final StringRedisTemplate redis;

    public EvalService(UserService users, RestaurantService restaurants, RiderService riders,
                       CustomerAddressService customers, PasswordEncoder encoder,
                       JwtService jwt, StringRedisTemplate redis) {
        this.users = users;
        this.restaurants = restaurants;
        this.riders = riders;
        this.customers = customers;
        this.encoder = encoder;
        this.jwt = jwt;
        this.redis = redis;
    }

    @Transactional
    public ActorsResponse seed(ActorsRequest req) {
        int capacity = req.riderCapacity() == null ? 2 : req.riderCapacity();
        Location near = req.near();
        String label = req.label() == null || req.label().isBlank() ? null : req.label().toLowerCase();

        List<RiderActor> riderActors = new ArrayList<>();
        for (int i = 0; i < req.riders(); i++) {
            User user = newUser(label, "rider", Role.RIDER);
            riders.create(user.id(), capacity);
            riderActors.add(new RiderActor(user.id(), jwt.issueAccessToken(user), capacity));
        }

        List<Actor> restaurantActors = new ArrayList<>();
        for (int i = 0; i < req.restaurants(); i++) {
            User user = newUser(label, "restaurant", Role.RESTAURANT);
            String name = (label == null ? "Eval" : label) + " Restaurant " + (i + 1);
            restaurants.create(user.id(), name, near.lat(), near.lng(), true);
            restaurantActors.add(new Actor(user.id(), jwt.issueAccessToken(user)));
        }

        List<Actor> customerActors = new ArrayList<>();
        for (int i = 0; i < req.customers(); i++) {
            User user = newUser(label, "customer", Role.CUSTOMER);
            customers.create(user.id(), "Eval address " + (i + 1), near.lat(), near.lng());
            customerActors.add(new Actor(user.id(), jwt.issueAccessToken(user)));
        }

        // Put riders straight into Redis so they can be dispatched right away.
        long now = System.currentTimeMillis();
        for (RiderActor rider : riderActors) {
            redis.opsForGeo().add(RIDER_GEO_KEY, new Point(near.lng(), near.lat()), rider.id().toString());
            redis.opsForZSet().add(RIDER_HEARTBEAT_KEY, rider.id().toString(), now);
        }

        return new ActorsResponse(riderActors, restaurantActors, customerActors);
    }

    /** eval-[label-]kind-uuid@tomato.local, so one run's accounts can be found later (e.g. the simulator's). */
    private User newUser(String label, String kind, Role role) {
        String email = "eval-" + (label == null ? "" : label + "-") + kind + "-" + UUID.randomUUID() + "@tomato.local";
        String hash = encoder.encode(UUID.randomUUID().toString());
        return users.create(email, hash, role);
    }

    public record ActorsRequest(
            @Min(0) @Max(1000) int riders,
            @Min(0) @Max(1000) int restaurants,
            @Min(0) @Max(1000) int customers,
            @NotNull @Valid Location near,
            @JsonProperty("rider_capacity") @Min(1) @Max(10) Integer riderCapacity,
            // Optional and not part of the PDF hook: tags this run's accounts. Graders can leave it out.
            @Size(max = 40) @Pattern(regexp = "^[A-Za-z0-9-]*$") String label) {
    }

    public record Location(
            @DecimalMin("-90") @DecimalMax("90") double lat,
            @DecimalMin("-180") @DecimalMax("180") double lng) {
    }

    public record ActorsResponse(List<RiderActor> riders, List<Actor> restaurants, List<Actor> customers) {
    }

    public record RiderActor(UUID id, String token, int capacity) {
    }

    public record Actor(UUID id, String token) {
    }
}
