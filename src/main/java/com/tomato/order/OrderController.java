package com.tomato.order;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.order.OrderDtos.CreateOrderRequest;
import com.tomato.order.OrderDtos.CreateResult;
import com.tomato.order.OrderDtos.OrderView;
import com.tomato.order.OrderDtos.ReasonBody;
import com.tomato.order.OrderDtos.StatusRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PostMapping
    public ResponseEntity<OrderView> create(
            Authentication auth,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request) {
        UUID customerId = UUID.fromString(auth.getName());
        CreateResult result = orders.create(customerId, idempotencyKey, request);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(result.order());
    }

    @GetMapping("/{id}")
    public OrderView get(Authentication auth, @PathVariable UUID id) {
        UUID callerId = UUID.fromString(auth.getName());
        return orders.get(id, callerId, roleOf(auth));
    }

    /** PDF contract route. Body: {"status": "ACCEPTED", "reason": "optional"}. */
    @PostMapping("/{id}/status")
    public OrderView changeStatus(Authentication auth, @PathVariable UUID id,
                                  @Valid @RequestBody StatusRequest body) {
        return orders.changeStatus(id, UUID.fromString(auth.getName()), roleOf(auth), body.status(), body.reason());
    }

    @PostMapping("/{id}/accept")
    public OrderView accept(Authentication auth, @PathVariable UUID id,
                            @RequestBody(required = false) @Valid ReasonBody body) {
        return act(auth, id, OrderAction.ACCEPT, body);
    }

    @PostMapping("/{id}/reject")
    public OrderView reject(Authentication auth, @PathVariable UUID id,
                            @RequestBody(required = false) @Valid ReasonBody body) {
        return act(auth, id, OrderAction.REJECT, body);
    }

    @PostMapping("/{id}/ready")
    public OrderView ready(Authentication auth, @PathVariable UUID id,
                           @RequestBody(required = false) @Valid ReasonBody body) {
        return act(auth, id, OrderAction.READY, body);
    }

    @PostMapping("/{id}/pickup")
    public OrderView pickup(Authentication auth, @PathVariable UUID id,
                            @RequestBody(required = false) @Valid ReasonBody body) {
        return act(auth, id, OrderAction.PICKUP, body);
    }

    @PostMapping("/{id}/deliver")
    public OrderView deliver(Authentication auth, @PathVariable UUID id,
                             @RequestBody(required = false) @Valid ReasonBody body) {
        return act(auth, id, OrderAction.DELIVER, body);
    }

    @PostMapping("/{id}/cancel")
    public OrderView cancel(Authentication auth, @PathVariable UUID id,
                            @RequestBody(required = false) @Valid ReasonBody body) {
        return act(auth, id, OrderAction.CANCEL, body);
    }

    private OrderView act(Authentication auth, UUID id, OrderAction action, ReasonBody body) {
        String reason = body == null ? null : body.reason();
        return orders.act(id, UUID.fromString(auth.getName()), roleOf(auth), action, reason);
    }

    private static Role roleOf(Authentication auth) {
        return auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(a -> a.startsWith("ROLE_"))
                .map(a -> Role.valueOf(a.substring("ROLE_".length())))
                .findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "No role on token"));
    }
}
