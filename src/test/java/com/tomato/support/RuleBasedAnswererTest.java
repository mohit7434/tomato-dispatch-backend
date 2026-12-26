package com.tomato.support;

import com.tomato.support.DelayClassifier.Assessment;
import com.tomato.support.SupportTools.EtaInfo;
import com.tomato.support.SupportTools.OrderEvent;
import com.tomato.support.SupportTools.OrderInfo;
import com.tomato.support.SupportTools.RiderLocation;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RuleBasedAnswererTest {

    private final RuleBasedAnswerer rules = new RuleBasedAnswerer();
    private final Instant t = Instant.parse("2026-12-26T12:00:00Z");

    private SupportContext ctx(String status, String payment, boolean riderAssigned, Long eta,
                               DelayReason reason, long minutes, Long prepLeft, List<OrderEvent> events) {
        return new SupportContext(
                new OrderInfo(UUID.randomUUID(), status, payment, 2900, t, "Spice Hub"),
                events,
                new RiderLocation(riderAssigned, riderAssigned ? 18.52 : null, riderAssigned ? 73.85 : null, t, true),
                new EtaInfo(eta, eta == null ? "NO_RIDER_YET" : "TO_CUSTOMER"),
                new Assessment(reason, minutes, "detail"),
                prepLeft);
    }

    private SupportContext simple(String status, String payment, boolean rider, Long eta) {
        return ctx(status, payment, rider, eta, DelayReason.ON_TIME, 0, null, List.of());
    }

    // ---------------- intent ----------------

    @Test
    void detectsLateQuestions() {
        assertThat(Intent.detect("Why is my order late?")).isEqualTo(Intent.LATE);
        assertThat(Intent.detect("why is it taking so long")).isEqualTo(Intent.LATE);
        assertThat(Intent.detect("Still waiting for my food")).isEqualTo(Intent.LATE);
        assertThat(Intent.detect("Is there a delay?")).isEqualTo(Intent.LATE);
    }

    @Test
    void everythingElseIsWhere() {
        assertThat(Intent.detect("Where is my order?")).isEqualTo(Intent.WHERE);
        assertThat(Intent.detect("When will it arrive")).isEqualTo(Intent.WHERE);
        assertThat(Intent.detect("hello")).isEqualTo(Intent.WHERE);
        assertThat(Intent.detect("")).isEqualTo(Intent.WHERE);
    }

    // ---------------- where is my order? ----------------

    @Test
    void whereAnswersFollowTheRealStatus() {
        assertThat(rules.answer(Intent.WHERE, simple("PLACED", "PENDING", false, null))).contains("waiting for payment");
        assertThat(rules.answer(Intent.WHERE, simple("PLACED", "PAID", false, null))).contains("waiting for Spice Hub to accept");
        assertThat(rules.answer(Intent.WHERE, simple("READY", "PAID", false, null))).contains("finding a rider");
        assertThat(rules.answer(Intent.WHERE, simple("DELIVERED", "PAID", true, 0L))).contains("delivered");
    }

    @Test
    void preparingMentionsPrepTimeOnlyWhenKnown() {
        assertThat(rules.answer(Intent.WHERE, ctx("ACCEPTED", "PAID", false, null, DelayReason.ON_TIME, 0, 8L, List.of())))
                .contains("ready in about 8 min");
        assertThat(rules.answer(Intent.WHERE, ctx("ACCEPTED", "PAID", false, null, DelayReason.ON_TIME, 0, null, List.of())))
                .doesNotContain("min");
    }

    @Test
    void etaAppearsOnlyWhenThereIsOne() {
        assertThat(rules.answer(Intent.WHERE, simple("PICKED_UP", "PAID", true, 600L)))
                .contains("on the way").contains("about 10 min");
        assertThat(rules.answer(Intent.WHERE, simple("PICKED_UP", "PAID", true, null)))
                .doesNotContain("Estimated arrival");
    }

    @Test
    void cancelledExplainsReasonAndRefund() {
        List<OrderEvent> events = List.of(
                new OrderEvent(t, "ORDER_PLACED", null, "PLACED", null),
                new OrderEvent(t, "RESTAURANT_REJECTED", "ACCEPTED", "CANCELLED", "Out of ingredients"));
        String a = rules.answer(Intent.WHERE,
                ctx("CANCELLED", "REFUND_PENDING", false, null, DelayReason.ON_TIME, 0, null, events));
        assertThat(a).contains("restaurant couldn't take your order")
                .contains("Reason given: Out of ingredients")
                .contains("refund is being processed");
    }

    @Test
    void cancelReasonIgnoresLaterRefundRows() {
        // Real order of audit rows: the rejection, then the refund step writes its own row with its own reason.
        List<OrderEvent> events = List.of(
                new OrderEvent(t, "ORDER_PLACED", null, "PLACED", null),
                new OrderEvent(t, "RESTAURANT_REJECTED", "ACCEPTED", "CANCELLED", "Out of ingredients"),
                new OrderEvent(t, "REFUND_REQUESTED", "CANCELLED", "CANCELLED", "Rejected by restaurant"));
        String a = rules.answer(Intent.WHERE,
                ctx("CANCELLED", "REFUND_PENDING", false, null, DelayReason.ON_TIME, 0, null, events));
        assertThat(a).contains("Reason given: Out of ingredients").doesNotContain("Rejected by restaurant");
    }

    // ---------------- why is it late? ----------------

    @Test
    void lateAnswersFollowTheDelayReason() {
        assertThat(rules.answer(Intent.LATE, ctx("READY", "PAID", false, null, DelayReason.NO_RIDER, 7, null, List.of())))
                .contains("no rider is free nearby").contains("7 min");
        assertThat(rules.answer(Intent.LATE, ctx("PLACED", "PENDING", false, null, DelayReason.PAYMENT_PENDING, 12, null, List.of())))
                .contains("haven't received your payment");
        assertThat(rules.answer(Intent.LATE, ctx("PICKED_UP", "PAID", true, 300L, DelayReason.RIDER_OFFLINE, 3, null, List.of())))
                .contains("lost your rider's location");
        assertThat(rules.answer(Intent.LATE, ctx("ACCEPTED", "PAID", false, null, DelayReason.PREP_OVERRUN, 25, null, List.of())))
                .contains("25 min so far");
    }

    @Test
    void lateButOnTimeSaysSoAndGivesTheStatus() {
        assertThat(rules.answer(Intent.LATE, simple("PICKED_UP", "PAID", true, 600L)))
                .startsWith("Your order isn't running late.").contains("on the way");
    }

    @Test
    void lateQuestionAboutFinishedOrderJustGivesTheOutcome() {
        assertThat(rules.answer(Intent.LATE, simple("DELIVERED", "PAID", true, 0L)))
                .isEqualTo("Your order has been delivered.");
    }
}
