package com.tomato.support;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.UUID;

public final class SupportDtos {

    private SupportDtos() {
    }

    /** order_id is optional for customers (their current order is used); required for admins. */
    public record AskRequest(
            @NotBlank @Size(max = 500) String question,
            UUID orderId) {
    }

    /** The facts the answer was built from, so it can be checked against real data. */
    public record Facts(String paymentStatus, Long etaSeconds, String etaBasis, String delayDetail,
                        Double riderLat, Double riderLng, Boolean riderOnline) {
    }

    /** source: "rules" (templates) or, from step 8.3, "ai". */
    public record SupportAnswer(String answer, String source, UUID orderId, String status,
                                Long etaSeconds, String delayReason, Facts facts) {
    }
}
