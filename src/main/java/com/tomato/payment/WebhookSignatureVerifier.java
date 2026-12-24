package com.tomato.payment;

import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Checks X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>.
 * Rejects missing or malformed headers, wrong signatures, and timestamps outside the window.
 * Must be given the raw body bytes, before any JSON parsing.
 */
@Component
public class WebhookSignatureVerifier {

    private final WebhookProperties props;
    private final Clock clock;

    public WebhookSignatureVerifier(WebhookProperties props, Clock clock) {
        this.props = props;
        this.clock = clock;
    }

    public void verify(String header, byte[] rawBody) {
        if (header == null || header.isBlank()) {
            throw new InvalidWebhookSignatureException("Missing X-Signature header");
        }
        if (rawBody == null) {
            throw new InvalidWebhookSignatureException("Missing request body");
        }

        Long timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String part : header.split(",")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                throw new InvalidWebhookSignatureException("Malformed X-Signature header");
            }
            String key = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            if (key.equals("t")) {
                if (timestamp != null) {
                    throw new InvalidWebhookSignatureException("Malformed X-Signature header");
                }
                try {
                    timestamp = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    throw new InvalidWebhookSignatureException("Malformed X-Signature timestamp");
                }
            } else if (key.equals("v1")) {
                signatures.add(value);
            }
            // Unknown keys are ignored, so a future scheme can be added alongside v1.
        }
        if (timestamp == null || signatures.isEmpty()) {
            throw new InvalidWebhookSignatureException("Malformed X-Signature header");
        }

        long now = clock.instant().getEpochSecond();
        if (Math.abs(now - timestamp) > props.tolerance().toSeconds()) {
            throw new InvalidWebhookSignatureException("Webhook timestamp is outside the allowed window");
        }

        byte[] expected = HmacSha256.sign(props.secret(), timestamp, rawBody);
        for (String candidate : signatures) {
            byte[] given;
            try {
                given = HexFormat.of().parseHex(candidate.toLowerCase());
            } catch (IllegalArgumentException e) {
                continue;
            }
            // Constant-time comparison, so timing doesn't leak how much of the signature matched.
            if (MessageDigest.isEqual(expected, given)) {
                return;
            }
        }
        throw new InvalidWebhookSignatureException("Webhook signature does not match");
    }
}
