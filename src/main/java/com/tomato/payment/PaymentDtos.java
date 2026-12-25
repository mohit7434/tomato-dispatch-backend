package com.tomato.payment;

import com.tomato.payment.PaymentRepository.PaymentRow;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.UUID;

public final class PaymentDtos {

    private PaymentDtos() {
    }

    /** The customer chooses only the method. The amount always comes from the order. */
    public record InitiateRequest(@NotNull PaymentMethod paymentMethod) {
    }

    public enum SimulateOutcome {
        // Charge outcomes: customer (own order) or admin, payment must be PENDING.
        SUCCESS, FAILED, PENDING,
        // Refund outcomes: admin only, payment must be REFUND_PENDING.
        REFUNDED, REFUND_FAILED;

        public boolean isRefundOutcome() {
            return this == REFUNDED || this == REFUND_FAILED;
        }
    }

    public record SimulateRequest(@NotNull SimulateOutcome outcome) {
    }

    public record RefundRequest(@Size(max = 280) String reason) {
    }

    public record PaymentView(
            UUID id,
            UUID orderId,
            /** In paise, the same unit as the order total. */
            long amount,
            String currency,
            String paymentMethod,
            String status,
            String transactionId,
            String note,
            Instant createdAt,
            Instant updatedAt) {

        static PaymentView of(PaymentRow r) {
            return new PaymentView(r.id(), r.orderId(), r.amountCents(), r.currency(), r.paymentMethod(),
                    r.status(), r.transactionId(), r.note(), r.createdAt(), r.updatedAt());
        }
    }

    public record StatusView(UUID paymentId, String status) {
    }

    public record InitiateResult(PaymentView payment, boolean created) {
    }
}
