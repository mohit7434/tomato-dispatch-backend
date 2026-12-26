package com.tomato.support;

import org.springframework.stereotype.Component;

/**
 * English answers from templates, filled only from SupportContext (real data). Pure, unit-tested.
 * Used on its own when no AI is configured, and as the fallback whenever the AI fails.
 */
@Component
public class RuleBasedAnswerer {

    public String answer(Intent intent, SupportContext ctx) {
        return switch (intent) {
            case WHERE -> where(ctx);
            case LATE -> late(ctx);
        };
    }

    // ---------------- "where is my order?" ----------------

    String where(SupportContext ctx) {
        String status = ctx.order().status();
        return switch (status) {
            case "PLACED" -> "PAID".equals(ctx.order().paymentStatus())
                    ? "Your order is paid and waiting for " + ctx.order().restaurantName() + " to accept it."
                    : "Your order is placed and waiting for payment. The restaurant starts once payment goes through.";
            case "ACCEPTED" -> ctx.prepLeftMinutes() != null && ctx.prepLeftMinutes() > 0
                    ? ctx.order().restaurantName() + " is preparing your order. It should be ready in about "
                      + ctx.prepLeftMinutes() + " min."
                    : ctx.order().restaurantName() + " is preparing your order.";
            case "READY" -> ctx.rider().riderAssigned()
                    ? "A rider is heading to " + ctx.order().restaurantName() + " to pick up your order." + etaSentence(ctx)
                    : "Your food is ready and we're finding a rider nearby.";
            case "PICKED_UP" -> "Your rider has picked up your order and is on the way." + etaSentence(ctx);
            case "DELIVERED" -> "Your order has been delivered.";
            case "CANCELLED" -> cancelled(ctx);
            default -> "Your order's status is " + status + ".";
        };
    }

    private String cancelled(SupportContext ctx) {
        StringBuilder s = new StringBuilder(ctx.rejectedByRestaurant()
                ? "The restaurant couldn't take your order, so it was cancelled."
                : "Your order was cancelled.");
        String reason = ctx.cancelReason();
        if (reason != null) {
            s.append(" Reason given: ").append(reason.strip()).append('.');
        }
        switch (ctx.order().paymentStatus()) {
            case "REFUND_PENDING" -> s.append(" Your refund is being processed.");
            case "REFUNDED" -> s.append(" Your payment has been refunded.");
            case "REFUND_FAILED" -> s.append(" Your refund hit a problem; our team will sort it out.");
            default -> { }
        }
        return s.toString();
    }

    // ---------------- "why is it late?" ----------------

    String late(SupportContext ctx) {
        long m = ctx.delay().stageMinutes();
        return switch (ctx.delay().reason()) {
            case PAYMENT_PENDING ->
                    "We haven't received your payment yet, so the restaurant can't start. Please complete the payment.";
            case RESTAURANT_SLOW_TO_ACCEPT ->
                    "The restaurant hasn't accepted your order yet (paid " + m + " min ago). We're following up with them.";
            case PREP_OVERRUN ->
                    "The restaurant is taking longer than usual to prepare your order (" + m + " min so far).";
            case NO_RIDER ->
                    "Your food is ready, but no rider is free nearby yet (waiting " + m + " min). "
                    + "We keep trying and will assign one as soon as possible.";
            case RIDER_SLOW_TO_PICKUP ->
                    "Your rider is taking longer than expected to reach the restaurant." + etaSentence(ctx);
            case RIDER_OFFLINE ->
                    "We've temporarily lost your rider's location signal. Your order is still with them.";
            case IN_TRANSIT_DELAY ->
                    "Your rider is taking longer than expected on the way to you." + etaSentence(ctx);
            case ON_TIME -> isFinished(ctx) ? where(ctx) : "Your order isn't running late. " + where(ctx);
        };
    }

    private static boolean isFinished(SupportContext ctx) {
        return "DELIVERED".equals(ctx.order().status()) || "CANCELLED".equals(ctx.order().status());
    }

    /** " Estimated arrival: about N min." only when there is a real ETA. */
    private String etaSentence(SupportContext ctx) {
        Long s = ctx.eta().etaSeconds();
        if (s == null) {
            return "";
        }
        long min = Math.max(1, Math.round(s / 60.0));
        return " Estimated arrival: about " + min + " min.";
    }
}
