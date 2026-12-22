package com.tomato.live.payment;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebhookSignatureVerifierTest {
    private final WebhookSignatureVerifier verifier = new WebhookSignatureVerifier();
    private final String secret = "test-webhook-secret";
    private final byte[] body = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\"}".getBytes(StandardCharsets.UTF_8);

    @Test
    void acceptsValidSignatureIncludingMultipleV1() {
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        String validHex = WebhookSignatureVerifier.computeHmacSha256Hex(secret, now.getEpochSecond(), body);
        String header = "t=" + now.getEpochSecond() + ",v1=deadbeef,v1=" + validHex;

        assertTrue(verifier.verify(secret, 300, header, body, now));
    }

    @Test
    void rejectsStaleTimestamp() {
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        long stale = now.getEpochSecond() - 301;
        String sig = WebhookSignatureVerifier.computeHmacSha256Hex(secret, stale, body);
        String header = "t=" + stale + ",v1=" + sig;

        assertFalse(verifier.verify(secret, 300, header, body, now));
    }

    @Test
    void rejectsTamperedBodyOrWrongSecret() {
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        String sig = WebhookSignatureVerifier.computeHmacSha256Hex(secret, now.getEpochSecond(), body);
        String header = "t=" + now.getEpochSecond() + ",v1=" + sig;

        assertFalse(verifier.verify(secret, 300, header, "tampered".getBytes(StandardCharsets.UTF_8), now));
        assertFalse(verifier.verify("other-secret", 300, header, body, now));
        assertFalse(verifier.verify("", 300, header, body, now));
    }
}
