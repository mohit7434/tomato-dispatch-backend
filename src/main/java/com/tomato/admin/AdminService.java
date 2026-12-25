package com.tomato.admin;

import com.tomato.admin.AdminDtos.CreateRestaurantRequest;
import com.tomato.admin.AdminDtos.CreateRiderRequest;
import com.tomato.admin.AdminDtos.OrderSummary;
import com.tomato.admin.AdminDtos.Page;
import com.tomato.admin.AdminDtos.PaymentSummary;
import com.tomato.admin.AdminDtos.RestaurantCreated;
import com.tomato.admin.AdminDtos.RiderCreated;
import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserService;
import com.tomato.common.error.ApiException;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import com.tomato.payment.PaymentRepository;
import com.tomato.payment.PaymentStatus;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.RiderService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Admin-only operations. The controller is only reachable with the ADMIN role. */
@Service
public class AdminService {

    private final UserService users;
    private final RestaurantService restaurants;
    private final RiderService riders;
    private final OrderRepository orders;
    private final PaymentRepository payments;
    private final PasswordEncoder encoder;
    private final TransactionTemplate tx;

    public AdminService(UserService users, RestaurantService restaurants, RiderService riders,
                        OrderRepository orders, PaymentRepository payments,
                        PasswordEncoder encoder, TransactionTemplate tx) {
        this.users = users;
        this.restaurants = restaurants;
        this.riders = riders;
        this.orders = orders;
        this.payments = payments;
        this.encoder = encoder;
        this.tx = tx;
    }

    /** New restaurants start closed; the restaurant opens itself when ready. */
    public RestaurantCreated createRestaurant(CreateRestaurantRequest req) {
        User user = createAccount(req.email(), req.password(), Role.RESTAURANT,
                u -> restaurants.create(u.id(), req.name().trim(), req.lat(), req.lng(), false));
        return new RestaurantCreated(user.id(), user.email(), req.name().trim(), req.lat(), req.lng(), false);
    }

    /** New riders start OFFLINE; their first location ping brings them online. */
    public RiderCreated createRider(CreateRiderRequest req) {
        User user = createAccount(req.email(), req.password(), Role.RIDER,
                u -> riders.createOffline(u.id(), req.capacity()));
        return new RiderCreated(user.id(), user.email(), req.capacity(), "OFFLINE");
    }

    public Page<OrderSummary> listOrders(OrderStatus status, boolean unassigned, int limit, int offset) {
        var rows = orders.listOrders(status == null ? null : status.name(), unassigned, limit, offset).stream()
                .map(o -> new OrderSummary(o.id(), o.customerId(), o.restaurantId(), o.riderId(),
                        o.status(), o.paymentStatus(), o.totalCents(), o.createdAt()))
                .toList();
        return new Page<>(rows, limit, offset);
    }

    public Page<PaymentSummary> listPayments(PaymentStatus status, int limit, int offset) {
        var rows = payments.listByStatus(status == null ? null : status.name(), limit, offset).stream()
                .map(p -> new PaymentSummary(p.id(), p.orderId(), p.amountCents(), p.currency(),
                        p.paymentMethod(), p.status(), p.transactionId(), p.note(), p.createdAt(), p.updatedAt()))
                .toList();
        return new Page<>(rows, limit, offset);
    }

    private User createAccount(String email, String password, Role role,
                               java.util.function.Consumer<User> profile) {
        if (users.findByEmail(email).isPresent()) {
            throw emailTaken();
        }
        try {
            return tx.execute(status -> {
                User user = users.create(email, encoder.encode(password), role);
                profile.accept(user);
                return user;
            });
        } catch (DuplicateKeyException race) {
            throw emailTaken();
        }
    }

    private static ApiException emailTaken() {
        return new ApiException(HttpStatus.CONFLICT, "EMAIL_TAKEN", "An account with this email already exists");
    }
}
