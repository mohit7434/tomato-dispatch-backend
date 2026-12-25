package com.tomato.restaurant;

import com.tomato.common.error.ApiException;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import com.tomato.restaurant.MenuService.MenuItemRow;
import com.tomato.restaurant.RestaurantDtos.MenuItemRequest;
import com.tomato.restaurant.RestaurantDtos.MenuItemView;
import com.tomato.restaurant.RestaurantDtos.MenuView;
import com.tomato.restaurant.RestaurantDtos.OpenRequest;
import com.tomato.restaurant.RestaurantDtos.OrderSummary;
import com.tomato.restaurant.RestaurantDtos.Page;
import com.tomato.restaurant.RestaurantDtos.RestaurantProfileView;
import com.tomato.restaurant.RestaurantDtos.RestaurantView;
import com.tomato.restaurant.RestaurantService.RestaurantProfile;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Browsing (any logged-in role) and the restaurant's own management under /me.
 * The restaurant id for /me always comes from the JWT, so one restaurant can't touch another's menu or orders.
 */
@RestController
@RequestMapping("/api/restaurants")
public class RestaurantController {

    private final RestaurantService restaurants;
    private final MenuService menu;
    private final OrderRepository orders;

    public RestaurantController(RestaurantService restaurants, MenuService menu, OrderRepository orders) {
        this.restaurants = restaurants;
        this.menu = menu;
        this.orders = orders;
    }

    // ---------------- browsing: any logged-in role ----------------

    @GetMapping
    public Page<RestaurantView> list(@RequestParam(name = "include_closed", defaultValue = "false") boolean includeClosed,
                                     @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit,
                                     @RequestParam(defaultValue = "0") @Min(0) int offset) {
        var items = restaurants.list(includeClosed, limit, offset).stream()
                .map(r -> new RestaurantView(r.id(), r.name(), r.open(), r.lat(), r.lng()))
                .toList();
        return new Page<>(items, limit, offset);
    }

    /** Available items only. A closed restaurant's menu is still visible, with is_open = false. */
    @GetMapping("/{id}/menu")
    public MenuView publicMenu(@PathVariable UUID id) {
        Restaurant r = restaurants.findById(id).orElseThrow(RestaurantController::restaurantNotFound);
        return new MenuView(r.id(), r.open(), toViews(menu.listAvailable(id)));
    }

    // ---------------- the logged-in restaurant: /me ----------------

    @GetMapping("/me")
    public RestaurantProfileView me(Authentication auth) {
        return toProfile(restaurants.findProfile(callerId(auth)).orElseThrow(RestaurantController::restaurantNotFound));
    }

    /** Closing only stops new orders; orders already placed carry on. */
    @PutMapping("/me/open")
    public RestaurantProfileView setOpen(Authentication auth, @Valid @RequestBody OpenRequest req) {
        UUID id = callerId(auth);
        restaurants.findById(id).orElseThrow(RestaurantController::restaurantNotFound);
        restaurants.setOpen(id, req.isOpen());
        return toProfile(restaurants.findProfile(id).orElseThrow(RestaurantController::restaurantNotFound));
    }

    /** All items, including hidden ones, so they can be re-enabled. */
    @GetMapping("/me/menu")
    public List<MenuItemView> myMenu(Authentication auth) {
        return toViews(menu.listAll(callerId(auth)));
    }

    @PostMapping("/me/menu")
    @ResponseStatus(HttpStatus.CREATED)
    public MenuItemView addItem(Authentication auth, @Valid @RequestBody MenuItemRequest req) {
        boolean available = req.available() == null || req.available();
        return toView(menu.create(callerId(auth), req.name().trim(), req.price(), available));
    }

    /** Full replace of one item. A price change affects new orders only. */
    @PutMapping("/me/menu/{itemId}")
    public MenuItemView updateItem(Authentication auth, @PathVariable UUID itemId,
                                   @Valid @RequestBody MenuItemRequest req) {
        boolean available = req.available() == null || req.available();
        return menu.update(callerId(auth), itemId, req.name().trim(), req.price(), available)
                .map(RestaurantController::toView)
                .orElseThrow(RestaurantController::itemNotFound);
    }

    /** Soft delete: hides the item. Past orders are unaffected. */
    @DeleteMapping("/me/menu/{itemId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void hideItem(Authentication auth, @PathVariable UUID itemId) {
        if (!menu.hide(callerId(auth), itemId)) {
            throw itemNotFound();
        }
    }

    /** Incoming orders, e.g. ?status=PLACED. */
    @GetMapping("/me/orders")
    public Page<OrderSummary> myOrders(Authentication auth,
                                       @RequestParam(required = false) OrderStatus status,
                                       @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit,
                                       @RequestParam(defaultValue = "0") @Min(0) int offset) {
        var items = orders.listByRestaurant(callerId(auth), status == null ? null : status.name(), limit, offset)
                .stream()
                .map(o -> new OrderSummary(o.id(), o.customerId(), o.riderId(), o.status(),
                        o.paymentStatus(), o.totalCents(), o.createdAt()))
                .toList();
        return new Page<>(items, limit, offset);
    }

    // ---------------- helpers ----------------

    private static List<MenuItemView> toViews(List<MenuItemRow> rows) {
        return rows.stream().map(RestaurantController::toView).toList();
    }

    private static MenuItemView toView(MenuItemRow m) {
        return new MenuItemView(m.id(), m.name(), m.price(), m.available());
    }

    private static RestaurantProfileView toProfile(RestaurantProfile p) {
        return new RestaurantProfileView(p.id(), p.email(), p.name(), p.open(), p.lat(), p.lng());
    }

    private static UUID callerId(Authentication auth) {
        return UUID.fromString(auth.getName());
    }

    private static ApiException restaurantNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found");
    }

    private static ApiException itemNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "MENU_ITEM_NOT_FOUND", "Menu item not found");
    }
}
