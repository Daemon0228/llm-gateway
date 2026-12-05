package dev.daemon.gateway.ratelimit;

public record RateLimitDecision(
        boolean allowed,
        int currentRpm,
        int currentTpm,
        long retryAfterSeconds,
        String reason
) {
    public static RateLimitDecision permit(int rpm, int tpm) {
        return new RateLimitDecision(true, rpm, tpm, 0L, "OK");
    }

    public static RateLimitDecision reject(int rpm, int tpm, long retryAfterSeconds, String reason) {
        return new RateLimitDecision(false, rpm, tpm, Math.max(1L, retryAfterSeconds), reason);
    }
}
