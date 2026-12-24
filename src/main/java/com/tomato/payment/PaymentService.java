package com.tomato.payment;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderRepository.OrderRow;
import com.tomato.payment.MockPaymentGateway.SignedWebhook;
import com.tomato.payment.PaymentDtos.InitiateResult;
import com.tomato.payment.PaymentDtos.PaymentView;
import com.tomato.payment.PaymentDtos.SimulateOutcome;
import com.tomato.payment.PaymentDtos.StatusView;
import com.tomato.payment.PaymentRepository.PaymentRow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Payment business rules. Who may do what:
 * <ul>
 *   <li>initiate: the order's CUSTOMER only.</li>
 *   <li>view payment / status / history: the order's CUSTOMER, the order's RESTAURANT, or ADMIN.</li>
 *   <li>simulate a charge (SUCCESS / FAILED / PENDING): the order's CUSTOMER or ADMIN, eval mode only.</li>
 *   <li>simulate a refund result (REFUNDED / REFUND_FAILED): ADMIN only, eval mode only.</li>
 *   <li>manual refund: ADMIN only.</li>
 * </ul>
 * Payment never changes the order's status; it only changes payment_status.
 */
@Service
public class PaymentService {

    private final PaymentRepository payments;
    private final OrderRepository orders;
    private final MockPaymentGateway gateway;
    private final WebhookService webhooks;
    private final RefundService refunds;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final boolean evalEnabled;

    public PaymentService(PaymentRepository payments, OrderRepository orders, MockPaymentGateway gateway,
                          WebhookService webhooks, RefundService refunds, TransactionTemplate tx, Clock clock,
                          @Value("${tomato.eval.enabled:false}") boolean evalEnabled) {
        this.payments = payments;
        this.orders = orders;
        this.gateway = gateway;
        this.webhooks = webhooks;
        this.refunds = refunds;
        this.tx = tx;
        this.clock = clock;
        this.evalEnabled = evalEnabled;
    }

    // ---------------- customer: start paying ----------------

    public InitiateResult initiate(UUID orderId, UUID customerId, PaymentMethod method) {
        return tx.execute(status -> {
            OrderRow order = orders.lockOrder(orderId)
                    .filter(o -> customerId.equals(o.customerId()))
                    .orElseThrow(PaymentService::orderNotFound);
            if (!"PLACED".equals(order.status())) {
                throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_PAYABLE",
                        "Only an order in status PLACED can be paid");
            }
            if (!"PENDING".equals(order.paymentStatus())) {
                throw new ApiException(HttpStatus.CONFLICT, "ALREADY_PAID", "This order is already paid");
            }

            // Pay clicked twice: reuse the open attempt instead of creating a second one.
            List<PaymentRow> open = payments.lockByOrderAndStatus(orderId, PaymentStatus.PENDING);
            if (!open.isEmpty()) {
                return new InitiateResult(PaymentView.of(open.getFirst()), false);
            }

            Instant now = clock.instant();
            UUID paymentId = UUID.randomUUID();
            payments.insert(paymentId, orderId, order.totalCents(), method.name(), PaymentStatus.PENDING,
                    gateway.openTransaction(), null, now);
            orders.insertAudit(orderId, order.status(), order.status(), "PAYMENT_INITIATED",
                    customerId, Role.CUSTOMER.name(), null, now);
            return new InitiateResult(PaymentView.of(payments.findById(paymentId).orElseThrow()), true);
        });
    }

    // ---------------- customer / restaurant / admin: read ----------------

    public PaymentView get(UUID paymentId, UUID callerId, Role role) {
        PaymentRow p = payments.findById(paymentId).orElseThrow(PaymentService::paymentNotFound);
        requireViewer(p.orderId(), callerId, role);
        return PaymentView.of(p);
    }

    public StatusView status(UUID paymentId, UUID callerId, Role role) {
        PaymentView p = get(paymentId, callerId, role);
        return new StatusView(p.id(), p.status());
    }

    public List<PaymentView> history(UUID orderId, UUID callerId, Role role) {
        requireViewer(orderId, callerId, role);
        return payments.listByOrder(orderId).stream().map(PaymentView::of).toList();
    }

    // ---------------- testing: mock gateway outcomes ----------------

    public PaymentView simulate(UUID paymentId, UUID callerId, Role role, SimulateOutcome outcome) {
        if (!evalEnabled) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SIMULATOR_DISABLED",
                    "The payment simulator is only available when EVAL_ENABLED=true");
        }
        PaymentRow found = payments.findById(paymentId).orElseThrow(PaymentService::paymentNotFound);

        if (outcome.isRefundOutcome()) {
            if (role != Role.ADMIN) {
                throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only an admin can resolve refunds");
            }
            tx.executeWithoutResult(status -> resolveRefund(found.orderId(), paymentId, outcome));
            return PaymentView.of(payments.findById(paymentId).orElseThrow());
        }

        if (role != Role.ADMIN && role != Role.CUSTOMER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Your role cannot simulate payments");
        }
        boolean sendSuccess = Boolean.TRUE.equals(
                tx.execute(status -> resolveCharge(found.orderId(), paymentId, callerId, role, outcome)));

        if (sendSuccess) {
            // Outside the transaction: the gateway calls our webhook like a real provider would,
            // through the same signature check the graders use.
            SignedWebhook webhook = gateway.paymentSucceeded(found.orderId(), found.amountCents());
            webhooks.handle(webhook.signature(), webhook.body());
        }
        return PaymentView.of(payments.findById(paymentId).orElseThrow());
    }

    /** Returns true if a success webhook should be sent after commit. */
    private boolean resolveCharge(UUID orderId, UUID paymentId, UUID callerId, Role role, SimulateOutcome outcome) {
        OrderRow order = orders.lockOrder(orderId).orElseThrow(PaymentService::orderNotFound);
        if (role == Role.CUSTOMER && !callerId.equals(order.customerId())) {
            throw paymentNotFound();
        }
        PaymentRow p = payments.lockById(paymentId).orElseThrow(PaymentService::paymentNotFound);
        if (!PaymentStatus.PENDING.name().equals(p.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_NOT_PENDING",
                    "Only a PENDING payment can receive a charge result");
        }
        Instant now = clock.instant();
        return switch (outcome) {
            case SUCCESS -> true;
            case PENDING -> false; // still waiting on the gateway
            case FAILED -> {
                payments.settle(paymentId, PaymentStatus.FAILED, p.transactionId(), "Declined by mock gateway", now);
                orders.insertAudit(orderId, order.status(), order.status(), "PAYMENT_FAILED",
                        null, "SYSTEM", null, now);
                payments.recomputeOrderPaymentStatus(orderId, now);
                yield false;
            }
            default -> throw new IllegalStateException("Not a charge outcome: " + outcome);
        };
    }

    private void resolveRefund(UUID orderId, UUID paymentId, SimulateOutcome outcome) {
        OrderRow order = orders.lockOrder(orderId).orElseThrow(PaymentService::orderNotFound);
        PaymentRow p = payments.lockById(paymentId).orElseThrow(PaymentService::paymentNotFound);
        if (!PaymentStatus.REFUND_PENDING.name().equals(p.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "REFUND_NOT_PENDING",
                    "Only a REFUND_PENDING payment can receive a refund result");
        }
        Instant now = clock.instant();
        PaymentStatus result = outcome == SimulateOutcome.REFUNDED ? PaymentStatus.REFUNDED : PaymentStatus.REFUND_FAILED;
        payments.settle(paymentId, result, p.transactionId(), p.note(), now);
        orders.insertAudit(orderId, order.status(), order.status(),
                result == PaymentStatus.REFUNDED ? "REFUND_COMPLETED" : "REFUND_FAILED",
                null, "SYSTEM", null, now);
        payments.recomputeOrderPaymentStatus(orderId, now);
    }

    // ---------------- admin: manual refund ----------------

    /**
     * Admin-only refund. Allowed for a successful payment on a DELIVERED or CANCELLED order
     * (for example a goodwill refund), or to retry a REFUND_FAILED payment.
     * For an order still in progress, the admin cancels the order instead, which refunds automatically.
     */
    public PaymentView refund(UUID paymentId, UUID adminId, Role role, String reason) {
        if (role != Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only an admin can issue refunds");
        }
        PaymentRow found = payments.findById(paymentId).orElseThrow(PaymentService::paymentNotFound);
        tx.executeWithoutResult(status -> {
            OrderRow order = orders.lockOrder(found.orderId()).orElseThrow(PaymentService::orderNotFound);
            PaymentRow p = payments.lockById(paymentId).orElseThrow(PaymentService::paymentNotFound);

            boolean retry = PaymentStatus.REFUND_FAILED.name().equals(p.status());
            boolean finishedOrder = "DELIVERED".equals(order.status()) || "CANCELLED".equals(order.status());
            boolean paid = PaymentStatus.SUCCESS.name().equals(p.status());
            if (paid && !finishedOrder) {
                throw new ApiException(HttpStatus.CONFLICT, "REFUND_NOT_ALLOWED",
                        "Order is still in progress; cancel the order instead and it will be refunded");
            }
            if (!paid && !retry) {
                throw new ApiException(HttpStatus.CONFLICT, "REFUND_NOT_ALLOWED",
                        "Only a SUCCESS or REFUND_FAILED payment can be refunded");
            }

            Instant now = clock.instant();
            String why = "Refund by admin" + (reason == null || reason.isBlank() ? "" : ": " + reason);
            refunds.requestRefund(p, why, now);
            orders.insertAudit(order.id(), order.status(), order.status(), "REFUND_REQUESTED",
                    adminId, Role.ADMIN.name(), reason, now);
            payments.recomputeOrderPaymentStatus(order.id(), now);
        });
        return PaymentView.of(payments.findById(paymentId).orElseThrow());
    }

    // ---------------- helpers ----------------

    /** 404 for anyone who is not part of the order, so outsiders can't tell it exists. */
    private void requireViewer(UUID orderId, UUID callerId, Role role) {
        OrderRow order = orders.findOrder(orderId).orElseThrow(PaymentService::orderNotFound);
        boolean allowed = switch (role) {
            case ADMIN -> true;
            case CUSTOMER -> callerId.equals(order.customerId());
            case RESTAURANT -> callerId.equals(order.restaurantId());
            case RIDER -> false;
        };
        if (!allowed) {
            throw orderNotFound();
        }
    }

    private static ApiException orderNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
    }

    private static ApiException paymentNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "Payment not found");
    }
}
