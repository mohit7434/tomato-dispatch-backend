package com.tomato.order;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrderDtos {

    private OrderDtos() {
    }

    public record CreateOrderRequest(
            @NotNull UUID restaurantId,
            @NotEmpty @Size(max = 50) List<@Valid Line> items) {
    }

    public record Line(
            @NotNull UUID menuItemId,
            @Min(1) @Max(50) int quantity) {
    }

    /** Body for POST /api/orders/{id}/status. reason is kept only for cancellations and rejections. */
    public record StatusRequest(
            @NotNull OrderStatus status,
            @Size(max = 280) String reason) {
    }

    /** Optional body for action endpoints. */
    public record ReasonBody(@Size(max = 280) String reason) {
    }

    public record OrderView(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            String status,
            String paymentStatus,
            /** Order total in paise. A payment webhook's amount must equal this number. */
            long total,
            Instant createdAt,
            List<ItemView> items) {
    }

    /** unit_price is in paise, like total. */
    public record ItemView(String name, long unitPrice, int quantity) {
    }

    public record CreateResult(OrderView order, boolean created) {
    }
}
