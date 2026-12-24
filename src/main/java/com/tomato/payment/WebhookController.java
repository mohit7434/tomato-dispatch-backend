package com.tomato.payment;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Public endpoint: authenticated by X-Signature, not by JWT. */
@RestController
public class WebhookController {

    private final WebhookService webhooks;

    public WebhookController(WebhookService webhooks) {
        this.webhooks = webhooks;
    }

    /** The body is taken as raw bytes so the signature is checked on exactly what was sent. */
    @PostMapping("/api/payments/webhook")
    public WebhookService.WebhookResult receive(
            @RequestHeader(value = "X-Signature", required = false) String signature,
            @RequestBody(required = false) byte[] rawBody) {
        return webhooks.handle(signature, rawBody);
    }
}
