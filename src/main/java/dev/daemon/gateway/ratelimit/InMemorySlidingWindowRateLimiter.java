package dev.daemon.gateway.ratelimit;

import dev.daemon.gateway.config.GatewayProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory dual sliding-window rate limiter (RPM + TPM).
 */
@Component
@ConditionalOnProperty(name = "gateway.ratelimit.backend", havingValue = "memory", matchIfMissing = true)
public class InMemorySlidingWindowRateLimiter implements RateLimiter {

    private static final class WindowBucket {
        final Deque<long[]> events = new ArrayDeque<>(); // [timestampMs, tokens]
        int totalTokens = 0;
    }

    private final ConcurrentHashMap<String, WindowBucket> buckets = new ConcurrentHashMap<>();
    private final long windowMs;
    private final Clock clock;

    @Autowired
    public InMemorySlidingWindowRateLimiter(GatewayProperties properties) {
        this(properties.getRatelimit().getWindowMs(), Clock.systemUTC());
    }

    public InMemorySlidingWindowRateLimiter(long windowMs, Clock clock) {
        this.windowMs = windowMs;
        this.clock = clock;
    }

    @Override
    public RateLimitDecision tryAcquire(String key, int rpmLimit, int tpmLimit, int estimatedTokens) {
        long nowMs = clock.millis();
        long cutoff = nowMs - windowMs;
        int tokens = Math.max(0, estimatedTokens);

        WindowBucket bucket = buckets.computeIfAbsent(key, ignored -> new WindowBucket());
        synchronized (bucket) {
            while (!bucket.events.isEmpty() && bucket.events.peekFirst()[0] <= cutoff) {
                long[] evicted = bucket.events.pollFirst();
                bucket.totalTokens -= (int) evicted[1];
            }

            int currentRpm = bucket.events.size();
            int currentTpm = bucket.totalTokens;

            if (rpmLimit > 0 && currentRpm + 1 > rpmLimit) {
                long retrySec = calcRetryAfterSeconds(bucket, nowMs);
                return RateLimitDecision.reject(currentRpm, currentTpm, retrySec, "RPM limit exceeded");
            }

            if (tpmLimit > 0 && currentTpm + tokens > tpmLimit) {
                long retrySec = calcRetryAfterSeconds(bucket, nowMs);
                return RateLimitDecision.reject(currentRpm, currentTpm, retrySec, "TPM limit exceeded");
            }

            bucket.events.addLast(new long[]{nowMs, tokens});
            bucket.totalTokens += tokens;
            return RateLimitDecision.permit(currentRpm + 1, currentTpm + tokens);
        }
    }

    private long calcRetryAfterSeconds(WindowBucket bucket, long nowMs) {
        long[] oldest = bucket.events.peekFirst();
        if (oldest == null) {
            return 1L;
        }
        long waitMs = (oldest[0] + windowMs) - nowMs;
        return Math.max(1L, (waitMs + 999L) / 1000L);
    }
}
