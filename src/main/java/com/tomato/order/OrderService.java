package com.tomato.order;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.customer.CustomerAddress;
import com.tomato.customer.CustomerAddressService;
import com.tomato.order.OrderDtos.CreateOrderRequest;
import com.tomato.order.OrderDtos.CreateResult;
import com.tomato.order.OrderDtos.ItemView;
import com.tomato.order.OrderDtos.Line;
import com.tomato.order.OrderDtos.OrderView;
import com.tomato.order.OrderRepository.IdemRow;
import com.tomato.order.OrderRepository.ItemRow;
import com.tomato.order.OrderRepository.MenuItem;
import com.tomato.order.OrderRepository.OrderRow;
import com.tomato.dispatch.AssignmentService;
import com.tomato.dispatch.DispatchQueue;
import com.tomato.payment.RefundService;
import com.tomato.restaurant.Restaurant;
import com.tomato.tracking.TrackingService;
import com.tomato.restaurant.RestaurantService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class OrderService {

    private final OrderRepository orders;
    private final RestaurantService restaurants;
    private final CustomerAddressService addresses;
    private final TransactionTemplate tx;
    private final RefundService refunds;
    private final DispatchQueue dispatchQueue;
    private final AssignmentService assignments;
    private final TrackingService tracking;

    public OrderService(OrderRepository orders, RestaurantService restaurants,
                        CustomerAddressService addresses, TransactionTemplate tx, RefundService refunds,
                        DispatchQueue dispatchQueue, AssignmentService assignments, TrackingService tracking) {
        this.orders = orders;
        this.restaurants = restaurants;
        this.addresses = addresses;
        this.tx = tx;
        this.refunds = refunds;
        this.dispatchQueue = dispatchQueue;
        this.assignments = assignments;
        this.tracking = tracking;
    }

    /** Creates an order once per Idempotency-Key. A retry with the same body returns the same order. */
    public CreateResult create(UUID customerId, String idemKey, CreateOrderRequest req) {
        if (idemKey == null || idemKey.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED",
                    "Idempotency-Key header is required");
        }
        String hash = requestHash(req);

        Optional<IdemRow> existing = orders.findIdempotency(customerId, idemKey);
        if (existing.isPresent()) {
            return replay(existing.get(), hash);
        }
        try {
            return tx.execute(status -> placeNew(customerId, idemKey, hash, req));
        } catch (DuplicateKeyException race) {
            // A concurrent request with the same key won. Its order is the answer.
            IdemRow row = orders.findIdempotency(customerId, idemKey).orElseThrow(() -> race);
            return replay(row, hash);
        }
    }

    public OrderView get(UUID orderId, UUID callerId, Role role) {
        OrderRow order = orders.findOrder(orderId).orElseThrow(OrderService::notFound);
        if (!canView(order, callerId, role)) {
            // 404 rather than 403, so outsiders can't tell which orders exist.
            throw notFound();
        }
        return load(order);
    }

    /**
     * POST /api/orders/{id}/status: turns a target status into the matching action, so it follows
     * exactly the same role, ownership, payment and transition rules as the per-action routes.
     * 400 = a status no one can move an order to, 403 = wrong role for that status,
     * 404 = not your order, 409 = the order's current state doesn't allow it.
     */
    public OrderView changeStatus(UUID orderId, UUID callerId, Role role, OrderStatus target, String reason) {
        OrderAction action = switch (target) {
            case ACCEPTED -> OrderAction.ACCEPT;
            case READY -> OrderAction.READY;
            case PICKED_UP -> OrderAction.PICKUP;
            case DELIVERED -> OrderAction.DELIVER;
            case CANCELLED -> role == Role.RESTAURANT ? OrderAction.REJECT : OrderAction.CANCEL;
            case PLACED -> throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TARGET_STATUS",
                    "An order cannot be moved to PLACED");
        };
        return act(orderId, callerId, role, action, reason);
    }

    /** Applies one action in a single transaction: lock, check, conditional update, audit. */
    public OrderView act(UUID orderId, UUID callerId, Role role, OrderAction action, String reason) {
        if (!action.permits(role)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Your role cannot perform this action");
        }
        // A reason only means something for cancellations and rejections; elsewhere it is ignored.
        String kept = (action == OrderAction.CANCEL || action == OrderAction.REJECT) ? reason : null;
        return tx.execute(status -> applyAction(orderId, callerId, role, action, kept));
    }

    private OrderView applyAction(UUID orderId, UUID callerId, Role role, OrderAction action, String reason) {
        OrderRow row = orders.lockOrder(orderId).orElseThrow(OrderService::notFound);
        if (!isOwner(row, callerId, role, action)) {
            throw notFound();
        }
        if (action.requiresPayment() && !"PAID".equals(row.paymentStatus())) {
            throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_REQUIRED",
                    "Order must be paid before it can be accepted");
        }

        OrderStatus from = OrderStatus.valueOf(row.status());
        OrderStatus to = action.target();
        if (!action.sources().contains(from)) {
            if (action == OrderAction.REJECT) {
                throw new ApiException(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
                        "Cannot reject order in status " + from);
            }
            throw new IllegalOrderTransitionException(from, to);
        }
        OrderStateMachine.requireTransition(from, to);

        Instant now = Instant.now();
        if (orders.updateStatus(orderId, from.name(), to.name(), now) != 1) {
            throw new IllegalOrderTransitionException(from, to);
        }
        orders.insertAudit(orderId, from.name(), to.name(), action.auditAction(),
                callerId, role.name(), reason, now);

        // Food is ready: ask the background worker to find a rider, once this commits.
        if (to == OrderStatus.READY) {
            dispatchQueue.enqueueAfterCommit(orderId);
        }

        // A cancelled or rejected order gives back any money already taken, in the same transaction.
        if (to == OrderStatus.CANCELLED) {
            String why = action == OrderAction.REJECT ? "Rejected by restaurant" : "Cancelled by " + role.name();
            refunds.onOrderCancelled(orderId, why, now);
        }

        // The order is finished: expire open offers and give the rider's slot back, same transaction.
        if (to == OrderStatus.DELIVERED || to == OrderStatus.CANCELLED) {
            assignments.onOrderClosed(orderId, row.riderId());
        }

        // Live tracking: tell subscribers about the new status once this commits.
        tracking.publishStatusAfterCommit(orderId);

        return load(orders.findOrder(orderId).orElseThrow());
    }

    private CreateResult placeNew(UUID customerId, String idemKey, String hash, CreateOrderRequest req) {
        CustomerAddress address = addresses.findByCustomerId(customerId)
                .orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "NO_DELIVERY_ADDRESS",
                        "Customer has no delivery address"));
        Restaurant restaurant = restaurants.findById(req.restaurantId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND",
                        "Restaurant not found"));
        if (!restaurant.open()) {
            throw new ApiException(HttpStatus.CONFLICT, "RESTAURANT_CLOSED", "Restaurant is closed");
        }

        // Prices come from the menu, never from the request.
        List<PricedLine> priced = new ArrayList<>();
        long total = 0;
        for (Line line : req.items()) {
            MenuItem item = orders.findMenuItem(line.menuItemId())
                    .filter(m -> m.restaurantId().equals(req.restaurantId()) && m.available())
                    .orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "ITEM_UNAVAILABLE",
                            "Menu item is unavailable or belongs to another restaurant"));
            priced.add(new PricedLine(item, line.quantity()));
            total += item.priceCents() * line.quantity();
        }

        UUID orderId = UUID.randomUUID();
        Instant now = Instant.now();
        orders.insertOrder(orderId, customerId, req.restaurantId(), total,
                address.lat(), address.lng(), now);
        for (PricedLine p : priced) {
            orders.insertItem(orderId, p.item().id(), p.item().name(), p.item().priceCents(), p.quantity());
        }
        orders.insertAudit(orderId, null, "PLACED", "ORDER_PLACED", customerId, "CUSTOMER", null, now);
        orders.insertIdempotency(customerId, idemKey, hash, orderId, now);

        OrderRow row = orders.findOrder(orderId).orElseThrow();
        return new CreateResult(load(row), true);
    }

    private CreateResult replay(IdemRow row, String hash) {
        if (!row.bodySha256().equals(hash)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different request body");
        }
        OrderRow order = orders.findOrder(row.orderId()).orElseThrow();
        return new CreateResult(load(order), false);
    }

    private OrderView load(OrderRow row) {
        List<ItemView> items = orders.findItems(row.id()).stream()
                .map(OrderService::toItemView)
                .toList();
        return new OrderView(row.id(), row.customerId(), row.restaurantId(), row.riderId(),
                row.status(), row.paymentStatus(), row.totalCents(), row.createdAt(), items);
    }

    private static ItemView toItemView(ItemRow i) {
        return new ItemView(i.name(), i.unitPriceCents(), i.quantity());
    }

    private static boolean canView(OrderRow o, UUID callerId, Role role) {
        return switch (role) {
            case ADMIN -> true;
            case CUSTOMER -> callerId.equals(o.customerId());
            case RESTAURANT -> callerId.equals(o.restaurantId());
            case RIDER -> callerId.equals(o.riderId());
        };
    }

    private static boolean isOwner(OrderRow o, UUID callerId, Role role, OrderAction action) {
        return switch (action) {
            case ACCEPT, READY, REJECT -> callerId.equals(o.restaurantId());
            case PICKUP, DELIVER -> callerId.equals(o.riderId());
            case CANCEL -> role == Role.ADMIN || callerId.equals(o.customerId());
        };
    }

    /** Hashes the parsed request in a fixed order, so spacing and item order don't change it. */
    static String requestHash(CreateOrderRequest req) {
        String items = req.items().stream()
                .map(l -> l.menuItemId() + "x" + l.quantity())
                .sorted()
                .collect(Collectors.joining(","));
        String canonical = "restaurant=" + req.restaurantId() + ";items=" + items;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
    }

    private record PricedLine(MenuItem item, int quantity) {
    }
}
