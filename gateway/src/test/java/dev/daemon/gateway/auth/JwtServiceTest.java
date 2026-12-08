package dev.daemon.gateway.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.config.GatewayException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class JwtServiceTest {
    private static final String SECRET = "0123456789abcdef0123456789abcdef-test-secret";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void issuesAndVerifiesHs256TokensAndEnforcesExpiration() {
        var now = new AtomicReference<>(Instant.parse("2026-12-06T12:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        var jwt = new JwtService(json, clock, SECRET, 60);
        String token = jwt.issue(new AdminPrincipal(42L, "alice", 10, 7L));

        assertEquals(42L, jwt.verifyUserId("Bearer " + token));

        now.set(now.get().plusSeconds(60));
        var expired = assertThrows(GatewayException.class, () -> jwt.verifyUserId("Bearer " + token));
        assertEquals(401, expired.status());
        assertEquals("expired_token", expired.code());
    }

    @Test
    void rejectsTamperedPayloadsSkKeysAndAlgNone() {
        var jwt = new JwtService(json, Clock.systemUTC(), SECRET, 300);
        String valid = jwt.issue(new AdminPrincipal(9L, "bob", 5, 2L));
        String[] parts = valid.split("\\.");
        String forgedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"1\",\"role\":10,\"exp\":9999999999}".getBytes(StandardCharsets.UTF_8));
        var badSig = assertThrows(GatewayException.class,
                () -> jwt.verifyUserId("Bearer " + parts[0] + "." + forgedPayload + "." + parts[2]));
        assertEquals(401, badSig.status());

        var skRejected = assertThrows(GatewayException.class,
                () -> jwt.verifyUserId("Bearer sk-1234567890abcdef"));
        assertEquals(401, skRejected.status());

        String noneHeader = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        assertThrows(GatewayException.class,
                () -> jwt.verifyUserId("Bearer " + noneHeader + "." + parts[1] + "." + parts[2]));
        assertThrows(GatewayException.class,
                () -> jwt.verifyUserId("Bearer " + noneHeader + "." + parts[1] + "."));
    }

    @Test
    void failsClosedWithoutSecretAndRejectsShortSecrets() {
        assertThrows(IllegalStateException.class,
                () -> new JwtService(json, Clock.systemUTC(), "too-short", 300));
        var unconfigured = new JwtService(json, Clock.systemUTC(), "", 300);
        var unavailable = assertThrows(GatewayException.class,
                () -> unconfigured.issue(new AdminPrincipal(1L, "admin", 10, 1L)));
        assertEquals(503, unavailable.status());
        assertEquals("jwt_unavailable", unavailable.code());
    }
}
