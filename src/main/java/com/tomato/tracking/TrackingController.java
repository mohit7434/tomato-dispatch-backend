package com.tomato.tracking;

import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.SecurityConfig;
import com.tomato.common.error.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;

/**
 * PDF contract: GET /api/orders/{id}/track (SSE). The order's customer, or an admin, receives:
 * a "snapshot" event straight away, then "status" and "location" events as they happen, and a
 * heartbeat comment every 15 s. The stream closes after DELIVERED or CANCELLED.
 */
@RestController
public class TrackingController {

    public record TrackTokenResponse(String token, String tokenType, long expiresIn, String streamUrl) {
    }

    private final TrackingService tracking;
    private final TrackingRegistry registry;
    private final JwtService jwt;
    private final ObjectMapper mapper;
    private final long streamTimeoutMs;
    private final long tokenTtlSeconds;

    public TrackingController(TrackingService tracking, TrackingRegistry registry, JwtService jwt, ObjectMapper mapper,
                              @Value("${tomato.tracking.stream-timeout-ms:1800000}") long streamTimeoutMs,
                              @Value("${tomato.tracking.stream-token-ttl-seconds:60}") long tokenTtlSeconds) {
        this.tracking = tracking;
        this.registry = registry;
        this.jwt = jwt;
        this.mapper = mapper;
        this.streamTimeoutMs = streamTimeoutMs;
        this.tokenTtlSeconds = tokenTtlSeconds;
    }

    /** For browsers: a 60-second, read-only token for this one order, to use as ?token=. */
    @PostMapping("/api/orders/{id}/track-token")
    public TrackTokenResponse trackToken(Authentication auth, @PathVariable UUID id) {
        UUID caller = UUID.fromString(auth.getName());
        Role role = roleOf((Jwt) auth.getPrincipal());
        requireViewer(id, caller, role);
        String token = jwt.issueStreamToken(caller, role, id, Duration.ofSeconds(tokenTtlSeconds));
        return new TrackTokenResponse(token, "stream", tokenTtlSeconds, "/api/orders/" + id + "/track?token=" + token);
    }

    @GetMapping(path = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter track(Authentication auth, @PathVariable UUID id, HttpServletRequest request) {
        Jwt token = (Jwt) auth.getPrincipal();
        String type = token.getClaimAsString("type");
        Object source = request.getAttribute(SecurityConfig.TOKEN_SOURCE);

        // A full access token never travels in a URL; a stream token only works in ?token= for its own order.
        if ("ACCESS".equals(type) && !"HEADER".equals(source)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Send access tokens in the Authorization header");
        }
        if ("STREAM".equals(type)) {
            if (!"QUERY".equals(source)) {
                throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Stream tokens go in ?token=");
            }
            if (!id.toString().equals(token.getClaimAsString("order_id"))) {
                throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "This stream token is for another order");
            }
        }
        requireViewer(id, UUID.fromString(token.getSubject()), roleOf(token));

        SseEmitter emitter = new SseEmitter(streamTimeoutMs);
        SseTrackingSink sink = new SseTrackingSink(emitter, mapper);

        // Register first, then snapshot: an event racing with the snapshot is at worst seen twice, never missed.
        registry.register(id, sink);
        emitter.onCompletion(() -> registry.unregister(id, sink));
        emitter.onTimeout(() -> {
            registry.unregister(id, sink);
            emitter.complete();
        });
        emitter.onError(e -> registry.unregister(id, sink));

        TrackingEvent snapshot = tracking.currentState(id, TrackingEvent.SNAPSHOT)
                .orElseThrow(TrackingController::notFound);
        try {
            sink.send(snapshot);
        } catch (IOException e) {
            registry.unregister(id, sink);
            emitter.completeWithError(e);
            return emitter;
        }
        if (snapshot.terminal()) {
            // Already DELIVERED or CANCELLED: nothing more will happen.
            registry.unregister(id, sink);
            emitter.complete();
        }
        return emitter;
    }

    /** The order's customer or an admin. Anyone else gets 404, so outsiders can't tell the order exists. */
    private void requireViewer(UUID orderId, UUID caller, Role role) {
        UUID customer = tracking.customerOf(orderId).orElseThrow(TrackingController::notFound);
        if (role != Role.ADMIN && !(role == Role.CUSTOMER && customer.equals(caller))) {
            throw notFound();
        }
    }

    private static Role roleOf(Jwt token) {
        return Role.valueOf(token.getClaimAsString("role"));
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
    }
}
