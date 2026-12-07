package dev.daemon.gateway.relay;

import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

final class CircuitBreaker {
    enum State { CLOSED, OPEN, HALF_OPEN }
    enum Outcome { SUCCESS, FAILURE, NEUTRAL }

    record Permit(long generation) { }

    private final RoutingSettings settings;
    private final LongSupplier time;
    private final boolean[] failed;
    private final long initialCooldown;
    private final long maximumCooldown;
    // 虚拟线程在 synchronized 竞争阻塞时可能钉住载体线程，统一采用 ReentrantLock。
    private final ReentrantLock lock = new ReentrantLock();
    private State state = State.CLOSED;
    private int samples;
    private int failures;
    private int cursor;
    private long generation;
    private long currentCooldown;
    private long openedAt;

    CircuitBreaker(RoutingSettings settings, LongSupplier time) {
        this.settings = settings;
        this.time = time;
        failed = new boolean[settings.window()];
        initialCooldown = settings.cooldown().toNanos();
        maximumCooldown = settings.maximumCooldown().toNanos();
        currentCooldown = initialCooldown;
    }

    State state() {
        lock.lock();
        try { return state; }
        finally { lock.unlock(); }
    }

    boolean canAttempt() {
        lock.lock();
        try { return canAttemptUnlocked(); }
        finally { lock.unlock(); }
    }

    private boolean canAttemptUnlocked() {
        return state == State.CLOSED || state == State.OPEN && time.getAsLong() - openedAt >= currentCooldown;
    }

    Permit tryAcquire() {
        lock.lock();
        try {
            if (!canAttemptUnlocked()) { return null; }
            if (state == State.OPEN) {
                transition(State.HALF_OPEN);
            }
            return new Permit(generation);
        } finally {
            lock.unlock();
        }
    }

    void complete(Permit permit, Outcome outcome) {
        lock.lock();
        try {
            // OPEN 之前仍在途的调用不能替半开探测决定状态。
            if (permit.generation() != generation) { return; }
            if (state == State.HALF_OPEN) {
                switch (outcome) {
                    case SUCCESS -> reset();
                    case FAILURE -> {
                        currentCooldown += Math.min(currentCooldown, maximumCooldown - currentCooldown);
                        open();
                    }
                    case NEUTRAL -> open();
                }
                return;
            }
            if (state != State.CLOSED || outcome == Outcome.NEUTRAL) { return; }
            if (samples < failed.length) {
                samples++;
            } else if (failed[cursor]) {
                failures--;
            }
            failed[cursor] = outcome == Outcome.FAILURE;
            if (failed[cursor]) { failures++; }
            cursor = (cursor + 1) % failed.length;
            if (samples >= settings.minimumCalls() && 100L * failures >= (long) settings.failurePercent() * samples) {
                open();
            }
        } finally {
            lock.unlock();
        }
    }

    private void open() {
        openedAt = time.getAsLong();
        transition(State.OPEN);
    }

    private void reset() {
        Arrays.fill(failed, false);
        samples = 0;
        failures = 0;
        cursor = 0;
        currentCooldown = initialCooldown;
        transition(State.CLOSED);
    }

    private void transition(State next) {
        state = next;
        generation++;
    }
}
