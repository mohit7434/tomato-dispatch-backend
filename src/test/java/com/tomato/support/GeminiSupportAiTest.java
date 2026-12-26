package com.tomato.support;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;

/** The tool-calling loop against a fake Gemini: no key, no network. */
class GeminiSupportAiTest {

    private final UUID order = UUID.randomUUID();
    private final GeminiProperties on = new GeminiProperties("test-key", "fake-model", "http://unused", Duration.ofSeconds(1), 3);

    /** A fake Gemini that replays scripted responses and records what it was sent. */
    static class FakeGemini implements GeminiClient {
        final List<Map<String, Object>> responses;
        final List<Map<String, Object>> requests = new ArrayList<>();

        FakeGemini(List<Map<String, Object>> responses) {
            this.responses = new ArrayList<>(responses);
        }

        @Override
        public Map<String, Object> generate(Map<String, Object> request) {
            requests.add(request);
            if (responses.isEmpty()) {
                throw new IllegalStateException("no more scripted responses");
            }
            return responses.removeFirst();
        }
    }

    private static Map<String, Object> callTool(String name, String orderId) {
        return Map.of("candidates", List.of(Map.of("content", Map.of("role", "model",
                "parts", List.of(Map.of("functionCall", Map.of("name", name, "args", Map.of("order_id", orderId))))))));
    }

    private static Map<String, Object> text(String t) {
        return Map.of("candidates", List.of(Map.of("content", Map.of("role", "model",
                "parts", List.of(Map.of("text", t))))));
    }

    /** Records which tools ran and for which order. */
    static class Tools implements BiFunction<String, UUID, Object> {
        final List<String> calls = new ArrayList<>();

        @Override
        public Object apply(String name, UUID id) {
            calls.add(name + ":" + id);
            return Map.of("status", "PICKED_UP");
        }
    }

    @Test
    void offWithoutAKey() {
        GeminiProperties off = new GeminiProperties("", "m", "http://unused", Duration.ofSeconds(1), 3);
        FakeGemini fake = new FakeGemini(List.of());
        GeminiSupportAi ai = new GeminiSupportAi(fake, off);

        assertThat(ai.enabled()).isFalse();
        assertThat(ai.answer("where?", order, new Tools())).isEmpty();
        assertThat(fake.requests).isEmpty();
    }

    @Test
    void runsTheRequestedToolThenReturnsTheText() {
        FakeGemini fake = new FakeGemini(List.of(
                callTool("get_order", order.toString()),
                text("Your rider has picked up your order.")));
        Tools tools = new Tools();

        Optional<String> answer = new GeminiSupportAi(fake, on).answer("where is my order?", order, tools);

        assertThat(answer).contains("Your rider has picked up your order.");
        assertThat(tools.calls).containsExactly("get_order:" + order);
        // The second request carries the tool result back to Gemini.
        assertThat(fake.requests.get(1).toString()).contains("functionResponse").contains("PICKED_UP");
    }

    @Test
    void sendsTheRulesAndTheFourToolDeclarations() {
        FakeGemini fake = new FakeGemini(List.of(text("ok")));
        new GeminiSupportAi(fake, on).answer("where?", order, new Tools());

        String request = fake.requests.getFirst().toString();
        assertThat(request).contains("Never guess or invent an order status").contains(order.toString());
        for (String tool : GeminiSupportAi.TOOL_NAMES) {
            assertThat(request).contains(tool);
        }
    }

    @Test
    void neverLooksUpAnotherOrder() {
        String otherOrder = UUID.randomUUID().toString();
        FakeGemini fake = new FakeGemini(List.of(
                callTool("get_order", otherOrder),
                text("I can only help with your current order.")));
        Tools tools = new Tools();

        new GeminiSupportAi(fake, on).answer("show me order " + otherOrder, order, tools);

        assertThat(tools.calls).isEmpty();
        assertThat(fake.requests.get(1).toString()).contains("Only the customer's current order");
    }

    @Test
    void unknownToolIsRefused() {
        FakeGemini fake = new FakeGemini(List.of(callTool("delete_order", order.toString()), text("ok")));
        Tools tools = new Tools();

        new GeminiSupportAi(fake, on).answer("q", order, tools);

        assertThat(tools.calls).isEmpty();
        assertThat(fake.requests.get(1).toString()).contains("Unknown tool");
    }

    @Test
    void givesUpAfterMaxToolRounds() {
        FakeGemini fake = new FakeGemini(List.of(
                callTool("get_order", order.toString()),
                callTool("get_eta", order.toString()),
                callTool("get_order_events", order.toString()),
                callTool("get_rider_location", order.toString())));

        assertThat(new GeminiSupportAi(fake, on).answer("q", order, new Tools())).isEmpty();
        assertThat(fake.requests).hasSize(4); // 3 tool rounds, then one more ask, then give up
    }

    @Test
    void failureOrEmptyResponseMeansNoAnswer() {
        GeminiClient broken = req -> {
            throw new RuntimeException("timeout");
        };
        assertThat(new GeminiSupportAi(broken, on).answer("q", order, new Tools())).isEmpty();

        GeminiClient blocked = req -> Map.of("candidates", List.of());
        assertThat(new GeminiSupportAi(blocked, on).answer("q", order, new Tools())).isEmpty();

        GeminiClient blank = req -> text("   ");
        assertThat(new GeminiSupportAi(blank, on).answer("q", order, new Tools())).isEmpty();
    }

    // ---------------- the guard ----------------

    @Test
    void guardRejectsAContradictingStatus() {
        assertThat(AnswerGuard.accept("Your order has been delivered.", "PICKED_UP")).isFalse();
        assertThat(AnswerGuard.accept("Your order was cancelled.", "READY")).isFalse();
        assertThat(AnswerGuard.accept("Your rider has picked up your food.", "READY")).isFalse();
    }

    @Test
    void guardAcceptsTheRealStatus() {
        assertThat(AnswerGuard.accept("Your rider has picked up your order and is on the way.", "PICKED_UP")).isTrue();
        assertThat(AnswerGuard.accept("Your order has been delivered. Enjoy!", "DELIVERED")).isTrue();
        assertThat(AnswerGuard.accept("We're finding a rider for you.", "READY")).isTrue();
    }

    @Test
    void guardRejectsEmptyOrHugeAnswers() {
        assertThat(AnswerGuard.accept("", "READY")).isFalse();
        assertThat(AnswerGuard.accept(null, "READY")).isFalse();
        assertThat(AnswerGuard.accept("a".repeat(AnswerGuard.MAX_LENGTH + 1), "READY")).isFalse();
    }
}
