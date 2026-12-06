package dev.daemon.gateway.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.config.GatewayException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class JwtService {
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();
    private final ObjectMapper json;
    private final Clock clock;
    private final SecretKeySpec signingKey;
    private final long ttlSeconds;

    public JwtService(ObjectMapper json,
                      Clock clock,
                      @Value("${gateway.jwt.secret:${JWT_SECRET:}}") String secret,
                      @Value("${gateway.jwt.ttl-seconds:28800}") long ttlSeconds) {
        if (ttlSeconds <= 0) {
            throw new IllegalStateException("gateway.jwt.ttl-seconds must be positive");
        }
        this.json = json;
        this.clock = clock;
        this.ttlSeconds = ttlSeconds;
        if (secret == null || secret.isBlank()) {
            this.signingKey = null;
            return;
        }
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalStateException("JWT_SECRET must be at least 32 UTF-8 bytes");
        }
        this.signingKey = new SecretKeySpec(keyBytes, "HmacSHA256");
    }

    public long ttlSeconds() {
        return ttlSeconds;
    }

    public String issue(AdminPrincipal principal) {
        requireKey();
        long issuedAt = Instant.now(clock).getEpochSecond();
        Map<String, Object> header = Map.of("alg", "HS256", "typ", "JWT");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", Long.toString(principal.userId()));
        payload.put("username", principal.username());
        payload.put("role", principal.role());
        payload.put("deptId", principal.deptId());
        payload.put("iat", issuedAt);
        payload.put("exp", issuedAt + ttlSeconds);
        try {
            String encodedHeader = URL_ENCODER.encodeToString(json.writeValueAsBytes(header));
            String encodedPayload = URL_ENCODER.encodeToString(json.writeValueAsBytes(payload));
            String signingInput = encodedHeader + "." + encodedPayload;
            String signature = URL_ENCODER.encodeToString(hmac(signingInput));
            return signingInput + "." + signature;
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to serialize JWT claims", failure);
        }
    }

    public long verifyUserId(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new GatewayException(401, "unauthorized", "A Bearer JWT is required");
        }
        String raw = authorization.substring(7).trim();
        if (raw.isEmpty() || raw.startsWith("sk-")) {
            throw new GatewayException(401, "invalid_token", "Management endpoints require a JWT");
        }
        requireKey();
        String[] parts = raw.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw new GatewayException(401, "invalid_token", "Malformed JWT");
        }
        byte[] providedSignature;
        byte[] headerBytes;
        byte[] payloadBytes;
        try {
            headerBytes = URL_DECODER.decode(parts[0]);
            payloadBytes = URL_DECODER.decode(parts[1]);
            providedSignature = URL_DECODER.decode(parts[2]);
        } catch (IllegalArgumentException invalidBase64) {
            throw new GatewayException(401, "invalid_token", "Malformed JWT encoding");
        }
        byte[] expectedSignature = hmac(parts[0] + "." + parts[1]);
        if (!MessageDigest.isEqual(expectedSignature, providedSignature)) {
            throw new GatewayException(401, "invalid_token", "Invalid JWT signature");
        }
        try {
            JsonNode header = json.readTree(headerBytes);
            // 显式限定签名算法，拒绝 alg=none 或算法降级。
            if (!"HS256".equals(header.path("alg").asText(null))) {
                throw new GatewayException(401, "invalid_token", "Unsupported JWT algorithm");
            }
            JsonNode payload = json.readTree(payloadBytes);
            JsonNode expNode = payload.get("exp");
            if (expNode == null || !expNode.canConvertToLong()) {
                throw new GatewayException(401, "invalid_token", "Missing JWT expiration");
            }
            if (expNode.asLong() <= Instant.now(clock).getEpochSecond()) {
                throw new GatewayException(401, "expired_token", "JWT has expired");
            }
            return Long.parseLong(payload.path("sub").asText());
        } catch (GatewayException rejected) {
            throw rejected;
        } catch (IOException | NumberFormatException malformed) {
            throw new GatewayException(401, "invalid_token", "Invalid JWT payload");
        }
    }

    private byte[] hmac(String signingInput) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(signingKey);
            return mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException failure) {
            throw new GatewayException(503, "jwt_unavailable", "JWT signing is unavailable");
        }
    }

    private void requireKey() {
        if (signingKey == null) {
            throw new GatewayException(503, "jwt_unavailable", "JWT signing key is not configured");
        }
    }
}
