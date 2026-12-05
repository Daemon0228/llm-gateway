package dev.daemon.gateway.ratelimit;

public interface RateLimiter {

    RateLimitDecision tryAcquire(String key, int rpmLimit, int tpmLimit, int estimatedTokens);
}
