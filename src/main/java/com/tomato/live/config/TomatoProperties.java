package com.tomato.live.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "tomato")
public record TomatoProperties(
        Jwt jwt,
        Eval eval,
        Payments payments,
        Eta eta,
        Dispatch dispatch,
        Location location,
        Sse sse,
        Ai ai,
        Flags flags
) {
    public record Jwt(String secret, String issuer, long ttlSeconds) {}
    public record Eval(boolean hooksEnabled) {}
    public record Payments(String webhookSecret, long signatureToleranceSeconds) {}
    public record Eta(double speedKmh, long prepBufferSeconds) {}
    public record Dispatch(int offerTimeoutSeconds, int cooldownSeconds, long pollIntervalMs, long sweeperIntervalMs) {}
    public record Location(int dbSyncTtlSeconds, int offlineThresholdSeconds, long offlineSweepIntervalMs) {}
    public record Sse(long keepaliveIntervalMs) {}
    public record Ai(String apiKey, String baseUrl, String model, int timeoutMs) {}
    public record Flags(boolean rateLimitEnabled, boolean surgeDispatchEnabled, boolean batchingEnabled) {}
}
