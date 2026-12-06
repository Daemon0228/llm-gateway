package dev.daemon.gateway.ratelimit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class RateLimiter {
    private static final Logger LOG = LoggerFactory.getLogger(RateLimiter.class);
    private static final RedisScript<Long> SCRIPT =
            RedisScript.of(new ClassPathResource("lua/sliding_window.lua"), Long.class);

    private final StringRedisTemplate redis;
    private final AtomicBoolean degraded = new AtomicBoolean();

    public RateLimiter(StringRedisTemplate redis) { this.redis = redis; }

    /**
     * Returns zero when admitted, otherwise the seconds to use in Retry-After.
     */
    public long retryAfterSeconds(long tokenId, int rpm, int tpm, long estimatedTokens, String requestId) {
        if (rpm <= 0 && tpm <= 0) { return 0; }
        String tag = "{" + tokenId + "}";
        try {
            Long waitMs = redis.execute(SCRIPT, List.of("rl:rpm:" + tag, "rl:tpm:" + tag),
                    Integer.toString(rpm), Integer.toString(tpm), Long.toString(estimatedTokens), requestId);
            if (waitMs == null) { return allowDuringFailure(); }
            if (degraded.compareAndSet(true, false)) { LOG.info("Redis rate limiting resumed"); }
            return Math.ceilDiv(waitMs, 1000);
        } catch (DataAccessException unavailable) {
            return allowDuringFailure();
        }
    }

    private long allowDuringFailure() {
        // 共享 Redis 故障时每个请求都会进入这里，只在进入降级状态时告警。
        if (degraded.compareAndSet(false, true)) {
            LOG.warn("Redis rate limiting unavailable; allowing requests");
        }
        return 0;
    }
}
