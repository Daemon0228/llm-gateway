package dev.daemon.gateway;

import dev.daemon.gateway.config.GatewayProperties;
import dev.daemon.gateway.ratelimit.InMemorySlidingWindowRateLimiter;
import dev.daemon.gateway.ratelimit.RateLimitDecision;
import dev.daemon.gateway.ratelimit.RedisSlidingWindowRateLimiter;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;

class RateLimiterTest {

    private static Clock mutableClock(AtomicLong millis) {
        return new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(millis.get());
            }
        };
    }

    @Test
    void inMemorySlidingWindowEnforcesRpmTpmAndWindowExpiry() {
        AtomicLong now = new AtomicLong(100_000L);
        InMemorySlidingWindowRateLimiter limiter = new InMemorySlidingWindowRateLimiter(60_000L, mutableClock(now));

        // Allow 2 requests within 60 RPM & 100 TPM
        assertTrue(limiter.tryAcquire("k1", 2, 100, 40).allowed());
        assertTrue(limiter.tryAcquire("k1", 2, 100, 40).allowed());

        // 3rd hits RPM limit
        RateLimitDecision rpmRejected = limiter.tryAcquire("k1", 2, 100, 10);
        assertFalse(rpmRejected.allowed());
        assertEquals("RPM limit exceeded", rpmRejected.reason());
        assertTrue(rpmRejected.retryAfterSeconds() >= 1);

        // Separate key tests TPM rejection before RPM hits
        assertTrue(limiter.tryAcquire("k2", 10, 100, 70).allowed());
        RateLimitDecision tpmRejected = limiter.tryAcquire("k2", 10, 100, 40);
        assertFalse(tpmRejected.allowed());
        assertEquals("TPM limit exceeded", tpmRejected.reason());

        // Advance clock past 60s window -> buckets slide and permit again
        now.addAndGet(61_000L);
        assertTrue(limiter.tryAcquire("k1", 2, 100, 40).allowed());
        assertTrue(limiter.tryAcquire("k2", 10, 100, 40).allowed());
    }

    @Test
    void redisRateLimiterHandlesLuaResultAndTimeoutFallbackPolicy() {
        StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
        GatewayProperties props = new GatewayProperties();
        props.getRatelimit().setBackend("redis");
        props.getRatelimit().setRedisFallback(GatewayProperties.RedisFallbackPolicy.FAIL_OPEN);

        RedisSlidingWindowRateLimiter limiter = new RedisSlidingWindowRateLimiter(redis, props);

        // Normal Lua allow response
        Mockito.when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(1L, 1L, 50L, 0L, 0L));
        assertTrue(limiter.tryAcquire("t1", 10, 1000, 50).allowed());

        // Normal Lua TPM reject response
        Mockito.when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(0L, 5L, 980L, 12L, 2L));
        RateLimitDecision rejected = limiter.tryAcquire("t1", 10, 1000, 50);
        assertFalse(rejected.allowed());
        assertEquals(12L, rejected.retryAfterSeconds());
        assertEquals("TPM limit exceeded", rejected.reason());

        // One-API Issue #761 simulation: Redis timeout -> FAIL_OPEN allows
        Mockito.when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new QueryTimeoutException("Redis command timed out"));
        assertTrue(limiter.tryAcquire("t1", 10, 1000, 50).allowed());

        // Switch policy to FAIL_CLOSED -> rejects cleanly with 5s Retry-After
        props.getRatelimit().setRedisFallback(GatewayProperties.RedisFallbackPolicy.FAIL_CLOSED);
        RateLimitDecision closedDecision = limiter.tryAcquire("t1", 10, 1000, 50);
        assertFalse(closedDecision.allowed());
        assertEquals(5L, closedDecision.retryAfterSeconds());
    }

    @Test
    void luaSlidingWindowScriptLoadsCleanlyFromClasspath() throws Exception {
        var resource = new org.springframework.core.io.ClassPathResource("lua/sliding_window_dual.lua");
        assertTrue(resource.exists());
        String script = new String(resource.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(script.contains("ZREMRANGEBYSCORE"));
        assertTrue(script.contains("PEXPIRE"));
    }
}
