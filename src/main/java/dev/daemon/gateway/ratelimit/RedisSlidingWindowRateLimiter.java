package dev.daemon.gateway.ratelimit;

import dev.daemon.gateway.config.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

/**
 * Atomic Redis + Lua dual sliding-window rate limiter (RPM + TPM).
 * Explicitly handles Redis timeouts / connection failures via configurable FAIL_OPEN / FAIL_CLOSED
 * fallback policy (addressing One-API Issue #761).
 */
@Component
@ConditionalOnProperty(name = "gateway.ratelimit.backend", havingValue = "redis")
public class RedisSlidingWindowRateLimiter implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisSlidingWindowRateLimiter.class);

    private final StringRedisTemplate redisTemplate;
    private final GatewayProperties properties;
    private final Clock clock;
    private final DefaultRedisScript<List> script;

    @Autowired
    public RedisSlidingWindowRateLimiter(StringRedisTemplate redisTemplate, GatewayProperties properties) {
        this(redisTemplate, properties, Clock.systemUTC());
    }

    public RedisSlidingWindowRateLimiter(StringRedisTemplate redisTemplate, GatewayProperties properties, Clock clock) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.clock = clock;
        this.script = new DefaultRedisScript<>();
        this.script.setScriptSource(new ResourceScriptSource(new ClassPathResource("lua/sliding_window_dual.lua")));
        this.script.setResultType(List.class);
    }

    @Override
    public RateLimitDecision tryAcquire(String key, int rpmLimit, int tpmLimit, int estimatedTokens) {
        String rpmKey = "gw:rl:rpm:" + key;
        String tpmKey = "gw:rl:tpm:" + key;
        long nowMs = clock.millis();
        long windowMs = properties.getRatelimit().getWindowMs();
        String memberId = UUID.randomUUID().toString();

        try {
            @SuppressWarnings("unchecked")
            List<Long> res = (List<Long>) redisTemplate.execute(
                    script,
                    List.of(rpmKey, tpmKey),
                    String.valueOf(nowMs),
                    String.valueOf(windowMs),
                    String.valueOf(rpmLimit),
                    String.valueOf(tpmLimit),
                    String.valueOf(Math.max(0, estimatedTokens)),
                    memberId
            );
            if (res == null || res.size() < 5) {
                return handleRedisError("Empty Redis Lua rate-limit response");
            }
            boolean allowed = res.get(0) == 1L;
            int rpm = res.get(1).intValue();
            int tpm = res.get(2).intValue();
            long retryAfter = res.get(3);
            long rejectCode = res.get(4);
            if (allowed) {
                return RateLimitDecision.permit(rpm, tpm);
            }
            String reason = rejectCode == 2L ? "TPM limit exceeded" : "RPM limit exceeded";
            return RateLimitDecision.reject(rpm, tpm, retryAfter, reason);
        } catch (DataAccessException ex) {
            log.warn("Redis rate limiter degraded due to backend error: {}", ex.getMessage());
            return handleRedisError(ex.getMessage());
        }
    }

    private RateLimitDecision handleRedisError(String detail) {
        if (properties.getRatelimit().getRedisFallback() == GatewayProperties.RedisFallbackPolicy.FAIL_CLOSED) {
            return RateLimitDecision.reject(0, 0, 5L, "Rate limiter unavailable (FAIL_CLOSED): " + detail);
        }
        return RateLimitDecision.permit(0, 0);
    }
}
