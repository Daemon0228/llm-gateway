package dev.daemon.gateway.relay;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static dev.daemon.gateway.relay.CircuitBreaker.Outcome.*;
import static dev.daemon.gateway.relay.CircuitBreaker.State.*;
import static org.junit.jupiter.api.Assertions.*;

class CircuitBreakerTest {
    private final AtomicLong time = new AtomicLong();
    private final CircuitBreaker breaker = new CircuitBreaker(
            new RoutingSettings(4, 4, 50, Duration.ofSeconds(5), Duration.ofSeconds(12)), time::get);

    @Test
    void rollingWindowEvictsOlderResultsAndNeutralCallsDoNotCount() {
        finish(FAILURE);
        finish(SUCCESS);
        finish(SUCCESS);
        finish(SUCCESS);
        finish(FAILURE);
        finish(NEUTRAL);
        assertEquals(CLOSED, breaker.state());
        finish(FAILURE);
        assertEquals(OPEN, breaker.state());
    }

    @Test
    void onlyOneContendingCallerClaimsProbeAndOldCompletionCannotResetIt() throws Exception {
        var old = breaker.tryAcquire();
        trip();
        breaker.complete(old, SUCCESS);
        assertEquals(OPEN, breaker.state());
        assertNull(breaker.tryAcquire());
        advance(5);
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(32);
        var permits = new ArrayList<Future<CircuitBreaker.Permit>>();
        try (var workers = Executors.newFixedThreadPool(32)) {
            for (int i = 0; i < 32; i++) {
                permits.add(workers.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return breaker.tryAcquire();
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            var won = new ArrayList<CircuitBreaker.Permit>();
            for (var future : permits) {
                var permit = future.get(5, TimeUnit.SECONDS);
                if (permit != null) { won.add(permit); }
            }
            assertEquals(1, won.size());
            assertEquals(HALF_OPEN, breaker.state());
            breaker.complete(old, FAILURE);
            assertEquals(HALF_OPEN, breaker.state());
            breaker.complete(won.getFirst(), SUCCESS);
        }
        assertEquals(CLOSED, breaker.state());
        assertNotNull(breaker.tryAcquire());
    }

    @Test
    void failedProbeDoublesCooldownUpToTheCapAndSuccessResetsIt() {
        trip();
        advance(5);
        finish(FAILURE);
        advance(9);
        assertNull(breaker.tryAcquire());
        advance(1);
        finish(FAILURE);
        advance(11);
        assertNull(breaker.tryAcquire());
        advance(1);
        finish(NEUTRAL);
        assertEquals(OPEN, breaker.state());
        assertNull(breaker.tryAcquire());
        advance(12);
        finish(SUCCESS);
        trip();
        advance(5);
        assertNotNull(breaker.tryAcquire());
    }

    private void trip() {
        for (int i = 0; i < 4; i++) { finish(FAILURE); }
        assertEquals(OPEN, breaker.state());
    }

    private void finish(CircuitBreaker.Outcome outcome) {
        var permit = breaker.tryAcquire();
        assertNotNull(permit);
        breaker.complete(permit, outcome);
    }

    private void advance(long seconds) { time.addAndGet(Duration.ofSeconds(seconds).toNanos()); }
}
