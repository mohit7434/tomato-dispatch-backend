package com.tomato.payment;

/** Status of one payment attempt. */
public enum PaymentStatus {
    PENDING,
    SUCCESS,
    FAILED,
    REFUND_PENDING,
    REFUNDED,
    REFUND_FAILED
}
