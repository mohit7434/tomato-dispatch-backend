package com.tomato.payment;

import com.tomato.common.error.ApiException;
import org.springframework.http.HttpStatus;

/** A forged, malformed or expired webhook. Rendered as a 401 ProblemDetail. */
public class InvalidWebhookSignatureException extends ApiException {

    public InvalidWebhookSignatureException(String detail) {
        super(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", detail);
    }
}
