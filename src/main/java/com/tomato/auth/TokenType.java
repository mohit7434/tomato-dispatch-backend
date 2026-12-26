package com.tomato.auth;

public enum TokenType {
    ACCESS,
    REFRESH,
    /** Short-lived, read-only, one order only: for ?token= on GET /api/orders/{id}/track. */
    STREAM
}
