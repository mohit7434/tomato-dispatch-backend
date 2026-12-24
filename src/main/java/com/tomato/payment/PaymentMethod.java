package com.tomato.payment;

/** Online methods only. Cash on delivery is not offered: the PDF accepts an order only after payment. */
public enum PaymentMethod {
    UPI,
    CARD
}
