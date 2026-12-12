package dev.daemon.gateway;

import dev.daemon.gateway.auth.TokenCache;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDateTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Import(AuthenticationIT.TestClockConfiguration.class)
class AuthenticationIT extends DatabaseIntegrationSupport {
    @Autowired StringRedisTemplate redis;
    @Autowired TokenCache cache;
    @Autowired AdjustableClock clock;

    @BeforeEach
    void resetClock() { clock.current.set(Instant.now()); }

    @Test
    void rejectsMissingMalformedAndUnknownKeysWithoutEchoingThem() throws Exception {
        var unknown = identity(null);
        jdbc.update("DELETE FROM tokens WHERE id=?", unknown.token());
        assertEquals(401, models(null).statusCode());
        assertEquals(401, models("Basic " + unknown.key()).statusCode());
        var rejected = models("Bearer " + unknown.key());
        assertEquals(401, rejected.statusCode());
        assertTrue(rejected.body().contains("\"error\""));
        assertFalse(rejected.body().contains(unknown.key()));
        assertTrue(rejected.headers().firstValue("X-Request-Id").orElseThrow().matches("[a-f0-9]{32}"));
    }

    @Test
    void authenticatesWithAHashAndCachesNoPlaintextKeyForFiveSeconds() throws Exception {
        var identity = identity(null);
        assertEquals(200, models("Bearer " + identity.key()).statusCode());
        assertEquals(identity.hash(), jdbc.queryForObject("SELECT key_hash FROM tokens WHERE id=?", String.class, identity.token()));
        String cached = redis.opsForValue().get("auth:v2:token:" + identity.hash());
        assertNotNull(cached);
        assertFalse(cached.contains(identity.key()));
        Long ttl = redis.getExpire("auth:v2:token:" + identity.hash());
        assertTrue(ttl != null && ttl > 0 && ttl <= 5);
    }

    @Test
    void rejectsDisabledTokenUserAndDepartment() throws Exception {
        var token = identity(null);
        jdbc.update("UPDATE tokens SET status=0 WHERE id=?", token.token());
        assertEquals(401, models("Bearer " + token.key()).statusCode());
        var user = identity(null);
        jdbc.update("UPDATE users SET status=0 WHERE id=?", user.user());
        assertEquals(401, models("Bearer " + user.key()).statusCode());
        var department = identity(null);
        jdbc.update("UPDATE departments SET status=0 WHERE id=?", department.department());
        assertEquals(401, models("Bearer " + department.key()).statusCode());
    }

    @Test
    void rejectsExpiredKeys() throws Exception {
        var identity = identity(null);
        jdbc.update("UPDATE tokens SET expires_at=? WHERE id=?", LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1), identity.token());
        assertEquals(401, models("Bearer " + identity.key()).statusCode());
    }

    @Test
    void checksExpiryAgainOnCacheHits() throws Exception {
        var identity = identity(null);
        LocalDateTime expiry = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).plusMinutes(1).withNano(0);
        jdbc.update("UPDATE tokens SET expires_at=? WHERE id=?", expiry.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")), identity.token());
        assertEquals(200, models("Bearer " + identity.key()).statusCode());
        var cachedExpiry = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                redis.opsForValue().get("auth:v2:token:" + identity.hash())).path("expiresAt");
        assertEquals(expiry, LocalDateTime.parse(cachedExpiry.asText()));
        clock.current.updateAndGet(time -> time.plusSeconds(120));
        assertTrue(Boolean.TRUE.equals(redis.hasKey("auth:v2:token:" + identity.hash())));
        assertEquals(401, models("Bearer " + identity.key()).statusCode());
    }

    @Test
    void corruptCacheFallsBackToRealMySql() throws Exception {
        var identity = identity(null);
        redis.opsForValue().set("auth:v2:token:" + identity.hash(), "invalid-json");
        assertEquals(200, models("Bearer " + identity.key()).statusCode());
    }

    @Test
    void invalidatingTheCacheMakesADisabledKeyFailImmediately() throws Exception {
        var identity = identity(null);
        assertEquals(200, models("Bearer " + identity.key()).statusCode());
        jdbc.update("UPDATE tokens SET status=0 WHERE id=?", identity.token());
        cache.evict(identity.hash());
        assertEquals(401, models("Bearer " + identity.key()).statusCode());
    }

    private HttpResponse<String> models(String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/models"));
        if (authorization != null) { request.header("Authorization", authorization); }
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfiguration {
        @Bean @Primary
        AdjustableClock testClock() { return new AdjustableClock(new AtomicReference<>(Instant.now()), ZoneOffset.UTC); }
    }

    static class AdjustableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;
        AdjustableClock(AtomicReference<Instant> current, ZoneId zone) { this.current = current; this.zone = zone; }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return new AdjustableClock(current, zone); }
        @Override public Instant instant() { return current.get(); }
    }
}
