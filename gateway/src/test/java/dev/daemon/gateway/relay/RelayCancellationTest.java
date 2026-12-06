package dev.daemon.gateway.relay;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.*;

class RelayCancellationTest {
    @Test
    void expiredAttemptCannotCloseFallbackOrItsStartedStream() throws Exception {
        try (var cancellation = new RelayCancellation()) {
            var first = cancellation.beginAttempt();
            var firstBody = new Body();
            first.attach(firstBody);
            cancellation.endAttempt(first);
            assertTrue(firstBody.closed);

            var fallback = cancellation.beginAttempt();
            var fallbackBody = new Body();
            fallback.attach(fallbackBody);
            first.timeout();
            assertFalse(fallbackBody.closed);

            fallback.beginWriting();
            fallback.timeout();
            assertTrue(fallback.startedWriting());
            assertFalse(fallbackBody.closed);
            cancellation.cancel("upstream_timeout");
            assertTrue(fallbackBody.closed);
        }
    }

    @Test
    void bodyArrivingAfterStartupTimeoutIsClosedImmediately() throws Exception {
        try (var cancellation = new RelayCancellation()) {
            var attempt = cancellation.beginAttempt();
            attempt.timeout();
            var late = new Body();
            assertThrows(IOException.class, () -> attempt.attach(late));
            assertTrue(late.closed);
            assertThrows(IOException.class, attempt::beginWriting);
            assertNull(cancellation.reason());
        }
    }

    private static final class Body extends InputStream {
        private boolean closed;

        @Override public int read() { return -1; }
        @Override public void close() { closed = true; }
    }
}
