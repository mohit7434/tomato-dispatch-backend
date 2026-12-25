package com.tomato.customer;

import com.tomato.common.error.ApiException;
import com.tomato.customer.CustomerAddressService.CustomerProfile;
import com.tomato.customer.CustomerDtos.OrderSummary;
import com.tomato.customer.CustomerDtos.Page;
import com.tomato.customer.CustomerDtos.ProfileView;
import com.tomato.customer.CustomerDtos.UpdateProfileRequest;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The logged-in customer's own data. The customer id always comes from the JWT,
 * never from the URL, so a customer can't read or change anyone else's profile or orders.
 */
@RestController
@RequestMapping("/api/customers/me")
public class CustomerController {

    private final CustomerAddressService customers;
    private final OrderRepository orders;

    public CustomerController(CustomerAddressService customers, OrderRepository orders) {
        this.customers = customers;
        this.orders = orders;
    }

    @GetMapping
    public ProfileView me(Authentication auth) {
        return toView(customers.findProfile(callerId(auth)).orElseThrow(CustomerController::notFound));
    }

    @PutMapping
    public ProfileView update(Authentication auth, @Valid @RequestBody UpdateProfileRequest req) {
        UUID id = callerId(auth);
        int updated = customers.updateProfile(id, req.name().trim(), req.phone().trim(),
                req.addressText().trim(), req.lat(), req.lng());
        if (updated == 0) {
            throw notFound();
        }
        return toView(customers.findProfile(id).orElseThrow(CustomerController::notFound));
    }

    @GetMapping("/orders")
    public Page<OrderSummary> orders(Authentication auth,
                                     @RequestParam(required = false) OrderStatus status,
                                     @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
                                     @RequestParam(defaultValue = "0") @Min(0) int offset) {
        var items = orders.listByCustomer(callerId(auth), status == null ? null : status.name(), limit, offset)
                .stream()
                .map(o -> new OrderSummary(o.id(), o.restaurantId(), o.riderId(), o.status(),
                        o.paymentStatus(), o.totalCents(), o.createdAt()))
                .toList();
        return new Page<>(items, limit, offset);
    }

    private static ProfileView toView(CustomerProfile p) {
        return new ProfileView(p.id(), p.email(), p.name(), p.phone(), p.addressText(), p.lat(), p.lng());
    }

    private static UUID callerId(Authentication auth) {
        return UUID.fromString(auth.getName());
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "Customer profile not found");
    }
}
