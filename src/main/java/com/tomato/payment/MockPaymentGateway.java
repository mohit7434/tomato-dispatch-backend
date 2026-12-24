package com.tomato.payment;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

/**
 * Stands in for a real payment gateway. It knows nothing about orders or business rules:
 * it only creates references and produces signed webhooks, like an outside provider would.
 */
@Component
public class MockPaymentGateway {

    private final WebhookSigner signer;
    private final ObjectMapper mapper;

    public MockPaymentGateway(WebhookSigner signer, ObjectMapper mapper) {
        this.signer = signer;
        this.mapper = mapper;
    }

    public record SignedWebhook(byte[] body, String signature) {
    }

    /** A gateway transaction reference for a new payment attempt. */
    public String openTransaction() {
        return "txn_" + UUID.randomUUID().toString().replace("-", "");
    }

    /** A gateway reference for a refund request. */
    public String requestRefund(String transactionId) {
        return "rfnd_" + UUID.randomUUID().toString().replace("-", "");
    }

    /** Builds a payment.succeeded event in the PDF format, signed with the webhook secret. */
    public SignedWebhook paymentSucceeded(UUID orderId, long amountCents) {
        WebhookEvent event = new WebhookEvent(
                "evt_" + UUID.randomUUID().toString().replace("-", ""),
                WebhookEvent.PAYMENT_SUCCEEDED,
                new WebhookEvent.Data(orderId.toString(), amountCents));
        byte[] body = mapper.writeValueAsBytes(event);
        return new SignedWebhook(body, signer.sign(body));
    }
}
