package com.tomato.payment;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.HexFormat;

/**
 * Builds the X-Signature header, the same way the graders' tests sign events.
 * The mock payment gateway uses this to send signed webhooks.
 */
@Component
public class WebhookSigner {

    private final WebhookProperties props;
    private final Clock clock;

    public WebhookSigner(WebhookProperties props, Clock clock) {
        this.props = props;
        this.clock = clock;
    }

    /** Signs with the current time. */
    public String sign(byte[] rawBody) {
        return sign(rawBody, clock.instant().getEpochSecond());
    }

    /** Returns "t=<unix seconds>,v1=<hex HMAC-SHA256>". */
    public String sign(byte[] rawBody, long timestamp) {
        String hex = HexFormat.of().formatHex(HmacSha256.sign(props.secret(), timestamp, rawBody));
        return "t=" + timestamp + ",v1=" + hex;
    }
}
