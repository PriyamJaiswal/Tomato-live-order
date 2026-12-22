package com.tomato.live.payment;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

@Component
public class WebhookSignatureVerifier {

    public boolean verify(String secret, long toleranceSeconds, String signatureHeader, byte[] rawBody, Instant now) {
        if (secret == null || secret.isBlank() || signatureHeader == null || signatureHeader.isBlank() || rawBody == null) {
            return false;
        }

        Long timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String value = trimmed.substring(eq + 1).trim();
            if ("t".equals(key)) {
                try {
                    timestamp = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if ("v1".equals(key) && !value.isEmpty()) {
                signatures.add(value.toLowerCase());
            }
        }

        if (timestamp == null || signatures.isEmpty()) {
            return false;
        }
        if (Math.abs(now.getEpochSecond() - timestamp) > toleranceSeconds) {
            return false;
        }

        String expectedHex = computeHmacSha256Hex(secret, timestamp, rawBody);
        byte[] expectedBytes = expectedHex.getBytes(StandardCharsets.UTF_8);

        boolean matched = false;
        for (String candidate : signatures) {
            byte[] candidateBytes = candidate.getBytes(StandardCharsets.UTF_8);
            if (MessageDigest.isEqual(expectedBytes, candidateBytes)) {
                matched = true;
            }
        }
        return matched;
    }

    public static String computeHmacSha256Hex(String secret, long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 computation failed", e);
        }
    }
}
