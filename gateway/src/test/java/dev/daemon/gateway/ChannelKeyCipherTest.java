package dev.daemon.gateway;

import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.relay.ChannelKeyCipher;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class ChannelKeyCipherTest {
    @Test
    void usesDifferentNoncesAndRestoresTheEnvironmentCredential() {
        String plaintext = credential();
        var cipher = new ChannelKeyCipher();
        byte[] first = cipher.encrypt(plaintext);
        byte[] second = cipher.encrypt(plaintext);
        assertFalse(Arrays.equals(first, second));
        assertTrue(MessageDigest.isEqual(plaintext.getBytes(StandardCharsets.UTF_8),
                cipher.decrypt(first).getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void tamperingWithCiphertextFailsWithoutExposingTheCredential() {
        var cipher = new ChannelKeyCipher();
        byte[] stored = cipher.encrypt(credential());
        stored[stored.length - 1] ^= 1;
        var failure = assertThrows(GatewayException.class, () -> cipher.decrypt(stored));
        assertEquals(503, failure.status());
        assertFalse(failure.getMessage().contains(credential()));
    }

    private String credential() {
        String key = System.getenv("M1_TEST_UPSTREAM_API_KEY");
        assertNotNull(key, "Set M1_TEST_UPSTREAM_API_KEY in the test process environment");
        return key;
    }
}
