package dev.daemon.gateway.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

@Component
public class TokenCache {
    private static final Logger LOG = LoggerFactory.getLogger(TokenCache.class);
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final ReentrantLock[] guards = new ReentrantLock[256];
    private final ConcurrentHashMap<String, Long> bypass = new ConcurrentHashMap<>();

    public TokenCache(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
        for (int i = 0; i < guards.length; i++) { guards[i] = new ReentrantLock(); }
    }

    public <T> T guard(String hash, Supplier<T> action) {
        var lock = guards[Math.floorMod(hash.hashCode(), guards.length)];
        lock.lock();
        try { return action.get(); }
        finally { lock.unlock(); }
    }

    public TokenPrincipal get(String hash) {
        if (bypassing(hash)) { return null; }
        try {
            String value = redis.opsForValue().get(key(hash));
            return value == null ? null : json.readValue(value, TokenPrincipal.class);
        } catch (DataAccessException | JsonProcessingException unavailable) {
            LOG.warn("Authentication cache unavailable; querying database");
            return null;
        }
    }

    public void put(String hash, TokenPrincipal principal) {
        if (bypassing(hash)) { return; }
        try {
            redis.opsForValue().set(key(hash), json.writeValueAsString(principal), Duration.ofSeconds(60));
        } catch (DataAccessException | JsonProcessingException unavailable) {
            LOG.warn("Authentication cache could not be updated");
        }
    }

    public void evict(String hash) {
        guard(hash, () -> {
            try {
                redis.delete(key(hash));
                bypass.remove(hash);
            } catch (DataAccessException unavailable) {
                // Redis 恢复后旧值可能还在，单实例暂时绕过该 Key 的缓存直到旧值到期。
                long now = System.nanoTime();
                bypass.entrySet().removeIf(e -> now - e.getValue() >= 0);
                bypass.put(hash, now + Duration.ofSeconds(65).toNanos());
                LOG.warn("Authentication cache invalidation failed; bypassing the stale entry");
            }
            return null;
        });
    }

    private boolean bypassing(String hash) {
        Long until = bypass.get(hash);
        if (until == null) { return false; }
        if (System.nanoTime() - until < 0) { return true; }
        bypass.remove(hash, until);
        return false;
    }

    private String key(String hash) { return "auth:token:" + hash; }
}
