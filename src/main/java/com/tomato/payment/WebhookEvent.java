package com.tomato.payment;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Webhook body from the PDF: {"id", "type", "data": {"order_id", "amount"}}.
 * amount is in the same unit as the order's total (paise).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WebhookEvent(String id, String type, Data data) {

    public static final String PAYMENT_SUCCEEDED = "payment.succeeded";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Data(@JsonProperty("order_id") String orderId, Long amount) {
    }
}
