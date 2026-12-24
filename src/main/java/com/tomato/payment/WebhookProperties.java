package com.tomato.payment;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** Webhook signing settings. The secret is separate from JWT_SECRET. */
@ConfigurationProperties(prefix = "tomato.payments.webhook")
public record WebhookProperties(String secret, Duration tolerance) {
}
