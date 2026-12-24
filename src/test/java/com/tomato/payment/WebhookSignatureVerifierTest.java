package com.tomato.payment;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookSignatureVerifierTest {

    private static final String SECRET = "whsec_aiopen_r2_test";
    private static final long NOW = 1_800_000_000L;
    private static final byte[] BODY = """
            {"id":"evt_1","type":"payment.succeeded","data":{"order_id":"o1","amount":2900}}"""
            .getBytes(StandardCharsets.UTF_8);

    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private final WebhookProperties props = new WebhookProperties(SECRET, Duration.ofMinutes(5));
    private final WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(props, clock);
    private final WebhookSigner signer = new WebhookSigner(props, clock);

    @Test
    void acceptsValidSignature() {
        assertThatCode(() -> verifier.verify(signer.sign(BODY), BODY)).doesNotThrowAnyException();
    }

    @Test
    void headerMatchesPdfFormat() {
        String header = signer.sign(BODY, NOW);
        assertThat(header).matches("t=" + NOW + ",v1=[0-9a-f]{64}");
    }

    @Test
    void matchesIndependentlyComputedHmac() throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] payload = (NOW + "." + new String(BODY, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
        String hex = HexFormat.of().formatHex(mac.doFinal(payload));
        assertThatCode(() -> verifier.verify("t=" + NOW + ",v1=" + hex, BODY)).doesNotThrowAnyException();
    }

    @Test
    void acceptsUppercaseHexAndSpaces() {
        String hex = signer.sign(BODY, NOW).split("v1=")[1].toUpperCase();
        assertThatCode(() -> verifier.verify("t=" + NOW + ", v1=" + hex, BODY)).doesNotThrowAnyException();
    }

    @Test
    void rejectsTamperedBody() {
        String header = signer.sign(BODY);
        byte[] tampered = new String(BODY, StandardCharsets.UTF_8).replace("2900", "1")
                .getBytes(StandardCharsets.UTF_8);
        assertRejected(header, tampered, "does not match");
    }

    @Test
    void rejectsWhitespaceChangeInBody() {
        String header = signer.sign(BODY);
        byte[] reformatted = (new String(BODY, StandardCharsets.UTF_8) + " ").getBytes(StandardCharsets.UTF_8);
        assertRejected(header, reformatted, "does not match");
    }

    @Test
    void rejectsWrongSecret() {
        WebhookSigner forger = new WebhookSigner(new WebhookProperties("attacker", Duration.ofMinutes(5)), clock);
        assertRejected(forger.sign(BODY), BODY, "does not match");
    }

    @Test
    void rejectsChangedTimestampWithOldSignature() {
        String hex = signer.sign(BODY, NOW).split("v1=")[1];
        assertRejected("t=" + (NOW - 10) + ",v1=" + hex, BODY, "does not match");
    }

    @Test
    void rejectsTimestampOlderThanFiveMinutes() {
        assertRejected(signer.sign(BODY, NOW - 301), BODY, "outside the allowed window");
    }

    @Test
    void rejectsTimestampMoreThanFiveMinutesAhead() {
        assertRejected(signer.sign(BODY, NOW + 301), BODY, "outside the allowed window");
    }

    @Test
    void acceptsTimestampAtWindowEdge() {
        assertThatCode(() -> verifier.verify(signer.sign(BODY, NOW - 300), BODY)).doesNotThrowAnyException();
        assertThatCode(() -> verifier.verify(signer.sign(BODY, NOW + 300), BODY)).doesNotThrowAnyException();
    }

    @Test
    void rejectsMissingHeader() {
        assertRejected(null, BODY, "Missing X-Signature");
        assertRejected("  ", BODY, "Missing X-Signature");
    }

    @Test
    void rejectsMalformedHeaders() {
        assertRejected("garbage", BODY, "Malformed");
        assertRejected("t=" + NOW, BODY, "Malformed");
        assertRejected("v1=abcd", BODY, "Malformed");
        assertRejected("t=abc,v1=abcd", BODY, "Malformed");
        assertRejected("t=1,t=2,v1=abcd", BODY, "Malformed");
    }

    @Test
    void rejectsNonHexSignature() {
        assertRejected("t=" + NOW + ",v1=not-hex", BODY, "does not match");
    }

    @Test
    void acceptsIfAnyOfSeveralSignaturesMatches() {
        String good = signer.sign(BODY, NOW).split("v1=")[1];
        assertThatCode(() -> verifier.verify("t=" + NOW + ",v1=" + "00".repeat(32) + ",v1=" + good, BODY))
                .doesNotThrowAnyException();
    }

    private void assertRejected(String header, byte[] body, String messagePart) {
        assertThatThrownBy(() -> verifier.verify(header, body))
                .isInstanceOf(InvalidWebhookSignatureException.class)
                .hasMessageContaining(messagePart);
    }
}
