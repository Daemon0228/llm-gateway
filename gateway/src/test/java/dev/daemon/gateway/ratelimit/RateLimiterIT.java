package dev.daemon.gateway.ratelimit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class RateLimiterIT {
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static LettuceConnectionFactory connections;
    static StringRedisTemplate redis;
    static RateLimiter limiter;

    @BeforeAll
    static void connect() {
        connections = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connections.afterPropertiesSet();
        redis = new StringRedisTemplate(connections);
        limiter = new RateLimiter(redis);
    }

    @AfterAll
    static void disconnect() {
        if (connections != null) { connections.destroy(); }
    }

    @Test
    void sixtyOutOfOneHundredConcurrentRequestsPassWithinOneSecond() throws Exception {
        assertEquals(0, limiter.retryAfterSeconds(1, 60, 1000, 1, "warm"));
        var ready = new CountDownLatch(100);
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<Long>>();
        int admitted = 0;
        long elapsedMs;
        try (var workers = Executors.newFixedThreadPool(100)) {
            for (int i = 0; i < 100; i++) {
                String request = Integer.toString(i);
                results.add(workers.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    return limiter.retryAfterSeconds(2, 60, 1000, 1, request);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            long started = System.nanoTime();
            start.countDown();
            for (var result : results) {
                long retry = result.get(10, TimeUnit.SECONDS);
                if (retry == 0) {
                    admitted++;
                } else {
                    assertTrue(retry >= 59 && retry <= 60);
                }
            }
            elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        }
        System.out.printf("M4 requests=100 rpm=60 admitted=%d rejected=%d elapsed_ms=%d%n",
                admitted, 100 - admitted, elapsedMs);
        assertTrue(elapsedMs < 1000, "The 100 Redis checks must complete within one second");
        assertEquals(60, admitted);
        assertEquals(60L, redis.opsForZSet().zCard("rl:rpm:{2}"));
        assertEquals(60L, redis.opsForZSet().zCard("rl:tpm:{2}"));
        long ttl = redis.getExpire("rl:tpm:{2}", TimeUnit.MILLISECONDS);
        assertTrue(ttl > 0 && ttl <= 60000);
    }

    @Test
    void tpmRejectionLeavesBothSetsUnchangedAndWaitsForEnoughTokens() {
        long now = redisTime();
        var zset = redis.opsForZSet();
        zset.add("rl:tpm:{3}", "older:3", now - 50000);
        zset.add("rl:tpm:{3}", "newer:5", now - 30000);
        assertEquals(0, limiter.retryAfterSeconds(3, 3, 10, 2, "fits"));
        long retry = limiter.retryAfterSeconds(3, 3, 10, 6, "denied");
        assertTrue(retry >= 29 && retry <= 30);
        assertEquals(1L, zset.zCard("rl:rpm:{3}"));
        assertEquals(3L, zset.zCard("rl:tpm:{3}"));
        assertNull(zset.score("rl:tpm:{3}", "denied:6"));
        assertEquals(60, limiter.retryAfterSeconds(4, 3, 10, 11, "oversized"));
        assertFalse(redis.hasKey("rl:rpm:{4}"));
        assertFalse(redis.hasKey("rl:tpm:{4}"));
    }

    @Test
    void expiredEntriesInBothSetsNoLongerCountAndRpmDenialDoesNotConsumeTpm() {
        long now = redisTime();
        var zset = redis.opsForZSet();
        zset.add("rl:rpm:{5}", "expired", now - 61000);
        zset.add("rl:tpm:{5}", "expired:10", now - 61000);
        assertEquals(0, limiter.retryAfterSeconds(5, 1, 10, 3, "admitted"));
        assertTrue(limiter.retryAfterSeconds(5, 1, 10, 3, "rpm-denied") > 0);
        assertEquals(1L, zset.zCard("rl:rpm:{5}"));
        assertEquals(1L, zset.zCard("rl:tpm:{5}"));
        assertNull(zset.score("rl:rpm:{5}", "expired"));
        assertNull(zset.score("rl:tpm:{5}", "expired:10"));
        assertEquals(0, limiter.retryAfterSeconds(6, 1, 10, 3, "other-key"));
    }

    @Test
    void retryAfterUsesTheLaterOfRpmAndTpm() {
        long now = redisTime();
        redis.opsForZSet().add("rl:rpm:{7}", "older", now - 50000);
        redis.opsForZSet().add("rl:tpm:{7}", "newer:8", now - 20000);
        long retry = limiter.retryAfterSeconds(7, 1, 10, 5, "denied");
        assertTrue(retry >= 39 && retry <= 40);
    }

    private long redisTime() {
        return redis.execute((RedisCallback<Long>) connection -> connection.serverCommands().time());
    }
}
