package dev.daemon.gateway.relay;

import dev.daemon.gateway.config.GatewayException;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

@Component
public class ChannelKeyCipher {
    private static final byte FORMAT = 1;
    private static final int NONCE_BYTES = 12;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    public ChannelKeyCipher() {
        String encoded = System.getenv("ENCRYPTION_KEY");
        if (encoded == null || encoded.isBlank()) {
            key = null;
            return;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(encoded);
            if (decoded.length != 32) {
                throw new IllegalArgumentException();
            }
            key = new SecretKeySpec(decoded, "AES");
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("ENCRYPTION_KEY must be a Base64-encoded 32-byte value");
        }
    }

    public byte[] encrypt(String upstreamKey) {
        requireKey();
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            byte[] encrypted = cipher.doFinal(upstreamKey.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(1 + NONCE_BYTES + encrypted.length).put(FORMAT).put(nonce).put(encrypted).array();
        } catch (GeneralSecurityException failure) {
            throw new GatewayException(503, "channel_key_unavailable", "Channel credentials are unavailable");
        }
    }

    public String decrypt(byte[] stored) {
        requireKey();
        if (stored == null || stored.length < 1 + NONCE_BYTES + 16 || stored[0] != FORMAT) {
            throw new GatewayException(503, "channel_key_unavailable", "Channel credentials are unavailable");
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(stored);
            buffer.get();
            byte[] nonce = new byte[NONCE_BYTES];
            buffer.get(nonce);
            byte[] encrypted = new byte[buffer.remaining()];
            buffer.get(encrypted);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException failure) {
            throw new GatewayException(503, "channel_key_unavailable", "Channel credentials are unavailable");
        }
    }

    private void requireKey() {
        if (key == null) {
            throw new GatewayException(503, "channel_key_unavailable", "Channel encryption is not configured");
        }
    }
}
