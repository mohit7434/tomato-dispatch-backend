package com.tomato.payment;

import com.tomato.common.error.ApiException;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderRepository.OrderRow;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * Handles signed payment webhooks. Order: verify signature on the raw bytes, parse,
 * then one transaction that locks the order, records the event id once, checks the amount,
 * and settles a payment. Payment never changes the order's status, only payment_status.
 */
@Service
public class WebhookService {

    private final WebhookSignatureVerifier verifier;
    private final ObjectMapper mapper;
    private final OrderRepository orders;
    private final PaymentRepository payments;
    private final TransactionTemplate tx;
    private final Clock clock;

    public WebhookService(WebhookSignatureVerifier verifier, ObjectMapper mapper, OrderRepository orders,
                          PaymentRepository payments, TransactionTemplate tx, Clock clock) {
        this.verifier = verifier;
        this.mapper = mapper;
        this.orders = orders;
        this.payments = payments;
        this.tx = tx;
        this.clock = clock;
    }

    public record WebhookResult(String result, UUID paymentId) {
    }

    public WebhookResult handle(String signatureHeader, byte[] rawBody) {
        verifier.verify(signatureHeader, rawBody);

        WebhookEvent event;
        try {
            event = mapper.readValue(rawBody, WebhookEvent.class);
        } catch (RuntimeException e) {
            throw malformed("Webhook body is not valid JSON");
        }
        if (event == null || isBlank(event.id()) || isBlank(event.type())) {
            throw malformed("Webhook must have id and type");
        }
        if (!WebhookEvent.PAYMENT_SUCCEEDED.equals(event.type())) {
            // Signed but not a type we act on yet.
            return new WebhookResult("ignored", null);
        }
        if (event.data() == null || isBlank(event.data().orderId()) || event.data().amount() == null) {
            throw malformed("payment.succeeded must have data.order_id and data.amount");
        }
        UUID orderId;
        try {
            orderId = UUID.fromString(event.data().orderId());
        } catch (IllegalArgumentException e) {
            throw malformed("data.order_id is not a valid id");
        }

        return tx.execute(status -> processSucceeded(event, orderId));
    }

    private WebhookResult processSucceeded(WebhookEvent event, UUID orderId) {
        Instant now = clock.instant();
        long amount = event.data().amount();

        // Lock order first, then payments: the same lock order everywhere avoids deadlocks.
        OrderRow order = orders.lockOrder(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        if (payments.insertEventIfNew(event.id(), event.type(), orderId, amount, now) == 0) {
            // Replay of an event we already processed: rejected, and nothing changes.
            throw new ApiException(HttpStatus.CONFLICT, "DUPLICATE_EVENT",
                    "This webhook event was already processed");
        }
        if (amount != order.totalCents()) {
            // Throwing rolls back the event row too, so a corrected event can still be processed.
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "AMOUNT_MISMATCH",
                    "Webhook amount does not match the order total");
        }

        String orderStatus = order.status();
        UUID paymentId;
        String result;

        if ("CANCELLED".equals(orderStatus)) {
            // Money arrived after the order was cancelled: it must go back.
            paymentId = settleOrInsert(orderId, amount, PaymentStatus.REFUND_PENDING, event.id(),
                    "Payment received for a cancelled order", now);
            orders.insertAudit(orderId, orderStatus, orderStatus, "PAYMENT_AFTER_CANCEL_REFUND_PENDING",
                    null, "SYSTEM", null, now);
            result = "refund_pending_order_cancelled";
        } else if (!"PENDING".equals(order.paymentStatus())) {
            // Already paid: this is a second charge. Keep the first, queue this one for refund.
            paymentId = UUID.randomUUID();
            payments.insert(paymentId, orderId, amount, null, PaymentStatus.REFUND_PENDING,
                    event.id(), "Duplicate payment for an already paid order", now);
            orders.insertAudit(orderId, orderStatus, orderStatus, "PAYMENT_DUPLICATE_REFUND_PENDING",
                    null, "SYSTEM", null, now);
            result = "duplicate_payment_refund_pending";
        } else {
            paymentId = settleOrInsert(orderId, amount, PaymentStatus.SUCCESS, event.id(), null, now);
            orders.insertAudit(orderId, orderStatus, orderStatus, "PAYMENT_SUCCEEDED",
                    null, "SYSTEM", null, now);
            result = "processed";
        }

        payments.recomputeOrderPaymentStatus(orderId, now);
        payments.linkEvent(event.id(), paymentId);
        return new WebhookResult(result, paymentId);
    }

    /** Settles the open attempt if one exists, otherwise records a new payment row. */
    private UUID settleOrInsert(UUID orderId, long amount, PaymentStatus status, String eventId,
                                String note, Instant now) {
        return payments.lockByOrderAndStatus(orderId, PaymentStatus.PENDING).stream().findFirst()
                .map(pending -> {
                    String txn = pending.transactionId() != null ? pending.transactionId() : eventId;
                    payments.settle(pending.id(), status, txn, note, now);
                    return pending.id();
                })
                .orElseGet(() -> {
                    UUID id = UUID.randomUUID();
                    payments.insert(id, orderId, amount, null, status, eventId, note, now);
                    return id;
                });
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static ApiException malformed(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "MALFORMED_WEBHOOK", detail);
    }
}
