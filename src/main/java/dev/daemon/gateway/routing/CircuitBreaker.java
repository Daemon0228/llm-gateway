package dev.daemon.gateway.routing;

import java.time.Clock;

/**
 * Thread-safe three-state circuit breaker (CLOSED -> OPEN -> HALF_OPEN -> CLOSED).
 */
public class CircuitBreaker {

    public enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private final int failureThreshold;
    private final long openDurationMs;
    private final int halfOpenMaxProbes;
    private final Clock clock;

    private State state = State.CLOSED;
    private int consecutiveFailures = 0;
    private long openedAtMs = 0L;
    private int halfOpenInFlight = 0;

    public CircuitBreaker(int failureThreshold, long openDurationMs, int halfOpenMaxProbes, Clock clock) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openDurationMs = Math.max(1L, openDurationMs);
        this.halfOpenMaxProbes = Math.max(1, halfOpenMaxProbes);
        this.clock = clock;
    }

    public synchronized boolean allowRequest() {
        long now = clock.millis();
        if (state == State.CLOSED) {
            return true;
        }
        if (state == State.OPEN) {
            if (now - openedAtMs >= openDurationMs) {
                state = State.HALF_OPEN;
                halfOpenInFlight = 1;
                return true;
            }
            return false;
        }
        // HALF_OPEN: admit limited probes
        if (halfOpenInFlight < halfOpenMaxProbes) {
            halfOpenInFlight++;
            return true;
        }
        return false;
    }

    public synchronized void recordSuccess() {
        consecutiveFailures = 0;
        halfOpenInFlight = 0;
        state = State.CLOSED;
    }

    public synchronized void recordFailure() {
        if (state == State.HALF_OPEN) {
            tripOpen();
            return;
        }
        consecutiveFailures++;
        if (consecutiveFailures >= failureThreshold) {
            tripOpen();
        }
    }

    private void tripOpen() {
        state = State.OPEN;
        openedAtMs = clock.millis();
        halfOpenInFlight = 0;
    }

    public synchronized State getState() {
        // Reflect automatic OPEN -> HALF_OPEN expiry on observation without admitting a probe
        if (state == State.OPEN && (clock.millis() - openedAtMs >= openDurationMs)) {
            return State.HALF_OPEN;
        }
        return state;
    }

    public synchronized int getFailureCount() {
        return consecutiveFailures;
    }
}
