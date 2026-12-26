package com.tomato.support;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.order.OrderStatus;
import com.tomato.support.DelayClassifier.Assessment;
import com.tomato.support.SupportDtos.AskRequest;
import com.tomato.support.SupportDtos.Facts;
import com.tomato.support.SupportDtos.SupportAnswer;
import com.tomato.support.SupportTools.Caller;
import com.tomato.support.SupportTools.RiderLocation;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * POST /api/support/ask. Gathers real data through the tools, then answers from it.
 * Step 8.2: rule-based answers only. The question text is used to pick the intent and is never stored.
 */
@Service
public class SupportService {

    private final SupportTools tools;
    private final DelayFactsRepository facts;
    private final DelayClassifier classifier;
    private final RuleBasedAnswerer rules;
    private final GeminiSupportAi ai;
    private final Clock clock;

    public SupportService(SupportTools tools, DelayFactsRepository facts, DelayClassifier classifier,
                          RuleBasedAnswerer rules, GeminiSupportAi ai, Clock clock) {
        this.tools = tools;
        this.facts = facts;
        this.classifier = classifier;
        this.rules = rules;
        this.ai = ai;
        this.clock = clock;
    }

    /**
     * Gathers the real data first (it is the fallback and the check). With a Gemini key, asks Gemini;
     * its answer is used only if AnswerGuard finds no status claim that contradicts the data.
     * Otherwise, or on any AI failure, the rule-based answer is returned.
     */
    public SupportAnswer ask(Caller caller, AskRequest req) {
        UUID orderId = resolveOrder(caller, req.orderId());
        SupportContext ctx = gather(orderId, caller);

        if (ai.enabled()) {
            Optional<String> aiText = ai.answer(req.question(), orderId, (name, id) -> toolResult(name, id, caller, ctx));
            if (aiText.isPresent() && AnswerGuard.accept(aiText.get(), ctx.order().status())) {
                return toAnswer(aiText.get(), "ai", ctx);
            }
        }
        Intent intent = Intent.detect(req.question());
        return toAnswer(rules.answer(intent, ctx), "rules", ctx);
    }

    /** What each tool returns to Gemini. get_order also carries the delay reason, so "why late?" has facts. */
    private Object toolResult(String name, UUID orderId, Caller caller, SupportContext ctx) {
        return switch (name) {
            case "get_order" -> {
                var o = tools.getOrder(orderId, caller);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("status", o.status());
                m.put("payment_status", o.paymentStatus());
                m.put("total_paise", o.total());
                m.put("created_at", o.createdAt().toString());
                m.put("restaurant_name", o.restaurantName());
                m.put("delay_reason", ctx.delay().reason().name());
                m.put("delay_detail", ctx.delay().reason() == DelayReason.ON_TIME ? null : ctx.delay().detail());
                m.put("prep_minutes_left", ctx.prepLeftMinutes());
                yield m;
            }
            case "get_order_events" -> Map.of("events", tools.getOrderEvents(orderId, caller));
            case "get_rider_location" -> tools.getRiderLocation(orderId, caller);
            case "get_eta" -> tools.getEta(orderId, caller);
            default -> Map.of("error", "Unknown tool");
        };
    }

    private UUID resolveOrder(Caller caller, UUID requested) {
        if (requested != null) {
            return requested; // access is checked by every tool
        }
        if (caller.role() == Role.CUSTOMER) {
            return tools.latestOrderOf(caller.id());
        }
        throw new ApiException(HttpStatus.BAD_REQUEST, "ORDER_ID_REQUIRED", "order_id is required for admins");
    }

    /** Calls all four tools (each checks access) and the delay classifier. */
    SupportContext gather(UUID orderId, Caller caller) {
        var order = tools.getOrder(orderId, caller);
        var events = tools.getOrderEvents(orderId, caller);
        var rider = tools.getRiderLocation(orderId, caller);
        var eta = tools.getEta(orderId, caller);
        DelayFacts f = facts.forOrder(orderId).orElse(null);
        Assessment delay = f == null ? new Assessment(DelayReason.ON_TIME, 0, "On time") : classifier.classify(f);
        return new SupportContext(order, events, rider, eta, delay, prepLeftMinutes(f));
    }

    /** Minutes of preparation still expected while ACCEPTED; null otherwise. */
    private Long prepLeftMinutes(DelayFacts f) {
        if (f == null || f.status() != OrderStatus.ACCEPTED || f.acceptedAt() == null) {
            return null;
        }
        long left = Duration.between(clock.instant(), f.acceptedAt().plus(Duration.ofMinutes(f.prepMinutes())))
                .toMinutes();
        return Math.max(0, left);
    }

    SupportAnswer toAnswer(String text, String source, SupportContext ctx) {
        RiderLocation r = ctx.rider();
        DelayReason reason = ctx.delay().reason();
        Facts shown = new Facts(ctx.order().paymentStatus(), ctx.eta().etaSeconds(), ctx.eta().basis(),
                reason == DelayReason.ON_TIME ? null : ctx.delay().detail(),
                r.riderAssigned() ? r.lat() : null, r.riderAssigned() ? r.lng() : null,
                r.riderAssigned() ? r.online() : null);
        return new SupportAnswer(text, source, ctx.order().orderId(), ctx.order().status(),
                ctx.eta().etaSeconds(), reason.name(), shown);
    }
}
