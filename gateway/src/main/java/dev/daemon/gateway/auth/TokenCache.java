package dev.daemon.gateway.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

@Component
public class TokenCache {
    private static final Logger LOG = LoggerFactory.getLogger(TokenCache.class);
    private static final String VALUE_TTL_SECONDS = "5";
    private static final String VERSION_FENCE_TTL_SECONDS = "60";

    /**
     * 仅当待回填数据的 auth_version 不低于 Redis 版本围栏时才写入缓存，防止跨实例旧读覆盖禁用/变更后的失效操作。
     */
    private static final DefaultRedisScript<Long> PUT_IF_NOT_STALE = new DefaultRedisScript<>("""
            local cur = tonumber(redis.call('GET', KEYS[2]))
            if cur and tonumber(ARGV[1]) < cur then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[2], 'EX', tonumber(ARGV[3]))
            if (not cur) or (tonumber(ARGV[1]) > cur) then
              redis.call('SET', KEYS[2], ARGV[1], 'EX', tonumber(ARGV[4]))
            end
            return 1
            """, Long.class);

    /**
     * 原子推进版本围栏并删除缓存条目；即使并发两次管理更新乱序到达 Redis，版本号也单调不回退。
     */
    private static final DefaultRedisScript<Long> EVICT_WITH_VERSION = new DefaultRedisScript<>("""
            local cur = tonumber(redis.call('GET', KEYS[2]))
            if (not cur) or (tonumber(ARGV[1]) >= cur) then
              redis.call('SET', KEYS[2], ARGV[1], 'EX', tonumber(ARGV[2]))
              redis.call('DEL', KEYS[1])
              return 1
            end
            return 0
            """, Long.class);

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

    public boolean put(String hash, TokenPrincipal principal) {
        if (bypassing(hash)) { return false; }
        try {
            Long written = redis.execute(PUT_IF_NOT_STALE, List.of(key(hash), versionKey(hash)),
                    Long.toString(principal.authVersion()), json.writeValueAsString(principal),
                    VALUE_TTL_SECONDS, VERSION_FENCE_TTL_SECONDS);
            return Long.valueOf(1L).equals(written);
        } catch (DataAccessException | JsonProcessingException unavailable) {
            LOG.warn("Authentication cache could not be updated");
            return false;
        }
    }

    public void evict(String hash) {
        guard(hash, () -> {
            try {
                redis.delete(key(hash));
                bypass.remove(hash);
            } catch (DataAccessException unavailable) {
                markBypass(hash);
            }
            return null;
        });
    }

    public void evict(String hash, long newVersion) {
        guard(hash, () -> {
            try {
                redis.execute(EVICT_WITH_VERSION, List.of(key(hash), versionKey(hash)),
                        Long.toString(newVersion), VERSION_FENCE_TTL_SECONDS);
                bypass.remove(hash);
            } catch (DataAccessException unavailable) {
                markBypass(hash);
            }
            return null;
        });
    }

    private void markBypass(String hash) {
        // 删除失败时本实例绕过缓存，其他实例最多保留一个短 TTL。
        long now = System.nanoTime();
        bypass.entrySet().removeIf(e -> now - e.getValue() >= 0);
        bypass.put(hash, now + Duration.ofSeconds(6).toNanos());
        LOG.warn("Authentication cache invalidation failed; bypassing the stale entry");
    }

    private boolean bypassing(String hash) {
        Long until = bypass.get(hash);
        if (until == null) { return false; }
        if (System.nanoTime() - until < 0) { return true; }
        bypass.remove(hash, until);
        return false;
    }

    private String key(String hash) { return "auth:v2:token:" + hash; }
    private String versionKey(String hash) { return "auth:v2:ver:" + hash; }
}
