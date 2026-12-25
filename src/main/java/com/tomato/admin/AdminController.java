package com.tomato.admin;

import com.tomato.admin.AdminDtos.CreateRestaurantRequest;
import com.tomato.admin.AdminDtos.CreateRiderRequest;
import com.tomato.admin.AdminDtos.OrderSummary;
import com.tomato.admin.AdminDtos.Page;
import com.tomato.admin.AdminDtos.PaymentSummary;
import com.tomato.admin.AdminDtos.RestaurantCreated;
import com.tomato.admin.AdminDtos.RiderCreated;
import com.tomato.order.OrderStatus;
import com.tomato.payment.PaymentStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Every route here needs the ADMIN role (SecurityConfig: /api/admin/**). */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final AdminService admin;

    public AdminController(AdminService admin) {
        this.admin = admin;
    }

    @PostMapping("/restaurants")
    @ResponseStatus(HttpStatus.CREATED)
    public RestaurantCreated createRestaurant(@Valid @RequestBody CreateRestaurantRequest request) {
        return admin.createRestaurant(request);
    }

    @PostMapping("/riders")
    @ResponseStatus(HttpStatus.CREATED)
    public RiderCreated createRider(@Valid @RequestBody CreateRiderRequest request) {
        return admin.createRider(request);
    }

    /** Find orders to act on, e.g. ?status=READY, or ?unassigned=true for READY orders no rider has taken yet. */
    @GetMapping("/orders")
    public Page<OrderSummary> orders(@RequestParam(required = false) OrderStatus status,
                                     @RequestParam(defaultValue = "false") boolean unassigned,
                                     @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit,
                                     @RequestParam(defaultValue = "0") @Min(0) int offset) {
        return admin.listOrders(status, unassigned, limit, offset);
    }

    /** Find payments to act on, e.g. ?status=REFUND_PENDING. */
    @GetMapping("/payments")
    public Page<PaymentSummary> payments(@RequestParam(required = false) PaymentStatus status,
                                         @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit,
                                         @RequestParam(defaultValue = "0") @Min(0) int offset) {
        return admin.listPayments(status, limit, offset);
    }
}
