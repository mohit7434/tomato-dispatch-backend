package com.tomato.payment;

import com.tomato.order.OrderRepository;
import com.tomato.payment.PaymentRepository.PaymentRow;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Refund rules shared by automatic refunds (order cancelled or rejected) and admin refunds.
 * Callers must already hold the order row lock and run inside a transaction.
 */
@Service
public class RefundService {

    private final PaymentRepository payments;
    private final OrderRepository orders;
    private final MockPaymentGateway gateway;

    public RefundService(PaymentRepository payments, OrderRepository orders, MockPaymentGateway gateway) {
        this.payments = payments;
        this.orders = orders;
        this.gateway = gateway;
    }

    /** Called in the same transaction that moved the order to CANCELLED. */
    public void onOrderCancelled(UUID orderId, String reason, Instant now) {
        // An unfinished attempt can no longer complete the order.
        for (PaymentRow open : payments.lockByOrderAndStatus(orderId, PaymentStatus.PENDING)) {
            payments.settle(open.id(), PaymentStatus.FAILED, open.transactionId(),
                    "Order cancelled before payment completed", now);
        }
        // Money already taken goes back.
        List<PaymentRow> paid = payments.lockByOrderAndStatus(orderId, PaymentStatus.SUCCESS);
        for (PaymentRow p : paid) {
            requestRefund(p, reason, now);
        }
        if (!paid.isEmpty()) {
            orders.insertAudit(orderId, "CANCELLED", "CANCELLED", "REFUND_REQUESTED",
                    null, "SYSTEM", reason, now);
        }
        payments.recomputeOrderPaymentStatus(orderId, now);
    }

    /** Asks the gateway for a refund and marks the payment REFUND_PENDING. */
    public void requestRefund(PaymentRow payment, String reason, Instant now) {
        String refundRef = gateway.requestRefund(payment.transactionId());
        payments.settle(payment.id(), PaymentStatus.REFUND_PENDING, payment.transactionId(),
                reason + " (refund ref " + refundRef + ")", now);
    }
}
