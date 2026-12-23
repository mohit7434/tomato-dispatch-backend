package com.tomato.order;

import com.tomato.auth.Role;

import java.util.EnumSet;
import java.util.Set;

/** The actions a participant can take on an order. Each maps to one target status. */
public enum OrderAction {

    ACCEPT(OrderStatus.ACCEPTED, "RESTAURANT_ACCEPTED", true),
    READY(OrderStatus.READY, "RESTAURANT_READY", false),
    REJECT(OrderStatus.CANCELLED, "RESTAURANT_REJECTED", false),
    PICKUP(OrderStatus.PICKED_UP, "RIDER_PICKED_UP", false),
    DELIVER(OrderStatus.DELIVERED, "RIDER_DELIVERED", false),
    CANCEL(OrderStatus.CANCELLED, "ORDER_CANCELLED", false);

    private final OrderStatus target;
    private final String auditAction;
    private final boolean requiresPayment;

    OrderAction(OrderStatus target, String auditAction, boolean requiresPayment) {
        this.target = target;
        this.auditAction = auditAction;
        this.requiresPayment = requiresPayment;
    }

    public OrderStatus target() {
        return target;
    }

    public String auditAction() {
        return auditAction;
    }

    public boolean requiresPayment() {
        return requiresPayment;
    }

    /** Which roles may call this action at all. Ownership is checked separately. */
    public boolean permits(Role role) {
        return switch (this) {
            case ACCEPT, READY, REJECT -> role == Role.RESTAURANT;
            case PICKUP, DELIVER -> role == Role.RIDER;
            case CANCEL -> role == Role.CUSTOMER || role == Role.ADMIN;
        };
    }

    /**
     * Statuses this action may start from: the state machine's sources for the target.
     * REJECT is narrowed to PLACED and ACCEPTED, because customers can cancel later.
     */
    public Set<OrderStatus> sources() {
        Set<OrderStatus> sources = EnumSet.noneOf(OrderStatus.class);
        for (OrderStatus from : OrderStatus.values()) {
            if (OrderStateMachine.canTransition(from, target)) {
                sources.add(from);
            }
        }
        if (this == REJECT) {
            sources.retainAll(EnumSet.of(OrderStatus.PLACED, OrderStatus.ACCEPTED));
        }
        return sources;
    }
}
