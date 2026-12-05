package dev.daemon.gateway.pricing;

/**
 * Per-1M-token rates expressed in micro-USD (1 USD = 1_000_000 micro-USD).
 * Note: 1 micro-USD per 1M tokens means cost = tokens * ratePerMillion / 1_000_000.
 * Here ratePerMillion is also stored in micro-USD (e.g. $2.50 / 1M tokens = 2_500_000L).
 */
public record ModelPricing(
        String model,
        long inputMicroPerMillion,
        long longContextThresholdTokens,
        long longContextInputMicroPerMillion,
        long cachedInputMicroPerMillion,
        long cacheWriteMicroPerMillion,
        long outputMicroPerMillion
) {
}
