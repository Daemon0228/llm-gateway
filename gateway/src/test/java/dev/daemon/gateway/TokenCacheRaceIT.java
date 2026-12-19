package dev.daemon.gateway;

import dev.daemon.gateway.auth.AdminPrincipal;
import dev.daemon.gateway.auth.JwtService;
import dev.daemon.gateway.auth.TokenCache;
import dev.daemon.gateway.mapper.TokenMapper;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class TokenCacheRaceIT extends DatabaseIntegrationSupport {
    @Autowired TokenMapper tokens;
    @Autowired TokenCache cache;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtService jwt;

    @Test
    void versionFenceBlocksCrossInstanceStaleWriteBackAfterKeyRevocation() throws Exception {
        var id = identity(null);
        String userJwt = jwt.issue(new AdminPrincipal(id.user(), "race-user", 1, id.department()));

        // 模拟实例 A 与实例 B 共享 Redis，但拥有各自独立的 JVM 锁（不经过同一个 TokenCache.guards）
        var instanceACache = new TokenCache(redis, new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());

        var aReadStale = new CountDownLatch(1);
        var bRevoked = new CountDownLatch(1);
        var stalePutSucceeded = new AtomicBoolean(true);

        try (var pool = Executors.newFixedThreadPool(2)) {
            // 实例 A：先从 MySQL 读到旧有效态 (status=1, auth_version=1)，在写回 Redis 前暂停
            var instanceA = pool.submit(() -> {
                var stalePrincipal = tokens.findByHash(id.hash());
                assertEquals(1, stalePrincipal.tokenStatus());
                assertEquals(1L, stalePrincipal.authVersion());
                aReadStale.countDown();
                assertTrue(bRevoked.await(5, TimeUnit.SECONDS));
                // 实例 B 已禁用 Key 并推进版本围栏到 2，实例 A 此时尝试把旧 v1 写回 Redis
                stalePutSucceeded.set(instanceACache.put(id.hash(), stalePrincipal));
                return null;
            });

            // 实例 B：通过真实管理接口 PATCH /api/tokens 禁用该 Key（MySQL status=0, auth_version=2 + Lua 推进围栏并删缓存）
            var instanceB = pool.submit(() -> {
                assertTrue(aReadStale.await(5, TimeUnit.SECONDS));
                var patch = patchToken(userJwt, "{\"id\":" + id.token() + ",\"status\":0}");
                assertEquals(200, patch.statusCode());
                bRevoked.countDown();
                return null;
            });

            instanceA.get(10, TimeUnit.SECONDS);
            instanceB.get(10, TimeUnit.SECONDS);
        }

        // 断言 Lua 版本围栏拒绝了旧读回写，Redis 缓存值仍为空，且围栏版本已推进至 2
        assertFalse(stalePutSucceeded.get(), "Stale v1 read must be rejected by Redis Lua version fence");
        assertNull(redis.opsForValue().get("auth:v2:token:" + id.hash()));
        assertEquals("2", redis.opsForValue().get("auth:v2:ver:" + id.hash()));

        // 紧接着的真实请求立即返回 401，不存在 5 秒陈旧窗口
        assertEquals(401, getModels(id.key()).statusCode());
    }

    @Test
    void monotonicVersionFenceSupportsDisableThenReEnableAndRejectsOutOfOrderEvict() throws Exception {
        var id = identity(null);
        String userJwt = jwt.issue(new AdminPrincipal(id.user(), "toggle-user", 1, id.department()));

        assertEquals(200, getModels(id.key()).statusCode());
        assertEquals("1", redis.opsForValue().get("auth:v2:ver:" + id.hash()));

        // v1 -> v2 (禁用)
        assertEquals(200, patchToken(userJwt, "{\"id\":" + id.token() + ",\"status\":0}").statusCode());
        assertEquals("2", redis.opsForValue().get("auth:v2:ver:" + id.hash()));
        assertEquals(401, getModels(id.key()).statusCode());

        // v2 -> v3 (重新启用)
        assertEquals(200, patchToken(userJwt, "{\"id\":" + id.token() + ",\"status\":1}").statusCode());
        assertEquals("3", redis.opsForValue().get("auth:v2:ver:" + id.hash()));
        assertEquals(200, getModels(id.key()).statusCode());
        assertNotNull(redis.opsForValue().get("auth:v2:token:" + id.hash()));

        // 模拟一条乱序迟到的旧版本 evict(v2)：不得倒退版本号，也不得误删 v3 缓存
        cache.evict(id.hash(), 2L);
        assertEquals("3", redis.opsForValue().get("auth:v2:ver:" + id.hash()));
        assertNotNull(redis.opsForValue().get("auth:v2:token:" + id.hash()));
    }

    private HttpResponse<String> patchToken(String bearerJwt, String jsonBody) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tokens"))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + bearerJwt)
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpResponse<String> getModels(String skKey) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/models"))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + skKey)
                .GET()
                .build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }
}
