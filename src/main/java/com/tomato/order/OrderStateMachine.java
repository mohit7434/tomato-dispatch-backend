package com.tomato.order;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static com.tomato.order.OrderStatus.ACCEPTED;
import static com.tomato.order.OrderStatus.CANCELLED;
import static com.tomato.order.OrderStatus.DELIVERED;
import static com.tomato.order.OrderStatus.PICKED_UP;
import static com.tomato.order.OrderStatus.PLACED;
import static com.tomato.order.OrderStatus.READY;

/**
 * The only legal order moves. Pure rules, no database.
 * A restaurant rejection is a cancellation from PLACED or ACCEPTED.
 * Cancellation is allowed until PICKED_UP.
 */
public final class OrderStateMachine {

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED;

    static {
        EnumMap<OrderStatus, Set<OrderStatus>> map = new EnumMap<>(OrderStatus.class);
        map.put(PLACED, EnumSet.of(ACCEPTED, CANCELLED));
        map.put(ACCEPTED, EnumSet.of(READY, CANCELLED));
        map.put(READY, EnumSet.of(PICKED_UP, CANCELLED));
        map.put(PICKED_UP, EnumSet.of(DELIVERED));
        map.put(DELIVERED, EnumSet.noneOf(OrderStatus.class));
        map.put(CANCELLED, EnumSet.noneOf(OrderStatus.class));
        ALLOWED = Collections.unmodifiableMap(map);
    }

    private OrderStateMachine() {
    }

    public static boolean canTransition(OrderStatus from, OrderStatus to) {
        return ALLOWED.get(from).contains(to);
    }

    public static Set<OrderStatus> allowedFrom(OrderStatus from) {
        return ALLOWED.get(from);
    }

    public static void requireTransition(OrderStatus from, OrderStatus to) {
        if (!canTransition(from, to)) {
            throw new IllegalOrderTransitionException(from, to);
        }
    }
}
