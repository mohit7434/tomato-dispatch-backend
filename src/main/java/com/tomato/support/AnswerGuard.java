package com.tomato.support;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The last line of "never invent a status": an AI answer that claims a different status than the
 * real one is thrown away, and the rule-based answer is used instead. Deliberately strict: when in
 * doubt (for example "not delivered yet"), it rejects, because the fallback is always correct.
 */
public final class AnswerGuard {

    static final int MAX_LENGTH = 800;

    /** Phrases that claim a status. */
    private static final Map<String, List<String>> CLAIMS = Map.of(
            "DELIVERED", List.of("delivered"),
            "CANCELLED", List.of("cancelled", "canceled"),
            "PICKED_UP", List.of("picked up", "out for delivery", "on the way to you", "on its way to you"),
            "ACCEPTED", List.of("being prepared", "is preparing", "are preparing"),
            "READY", List.of("ready for pickup", "food is ready", "order is ready"));

    private AnswerGuard() {
    }

    /** True if the answer is usable: not empty, not too long, and it claims no status but the real one. */
    public static boolean accept(String answer, String realStatus) {
        if (answer == null || answer.isBlank() || answer.length() > MAX_LENGTH) {
            return false;
        }
        String a = answer.toLowerCase(Locale.ROOT);
        for (var claim : CLAIMS.entrySet()) {
            if (claim.getKey().equals(realStatus)) {
                continue;
            }
            for (String phrase : claim.getValue()) {
                if (a.contains(phrase)) {
                    return false;
                }
            }
        }
        return true;
    }
}
