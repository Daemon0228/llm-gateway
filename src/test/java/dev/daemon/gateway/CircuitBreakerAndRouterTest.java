package dev.daemon.gateway;

import dev.daemon.gateway.config.GatewayProperties;
import dev.daemon.gateway.model.Channel;
import dev.daemon.gateway.routing.ChannelRepository;
import dev.daemon.gateway.routing.ChannelRouter;
import dev.daemon.gateway.routing.CircuitBreaker;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CircuitBreakerAndRouterTest {

    private static Clock mutableClock(AtomicLong millis) {
        return new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(millis.get());
            }
        };
    }

    @Test
    void threeStateCircuitBreakerTransitionsCorrectly() {
        AtomicLong now = new AtomicLong(1_000_000L);
        CircuitBreaker cb = new CircuitBreaker(2, 10_000L, 1, mutableClock(now));

        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        assertTrue(cb.allowRequest());

        cb.recordFailure();
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());

        cb.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, cb.getState());
        assertFalse(cb.allowRequest());

        // Advance past open duration -> transitions to HALF_OPEN, allows exactly 1 probe
        now.addAndGet(10_500L);
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.getState());
        assertTrue(cb.allowRequest());
        assertFalse(cb.allowRequest());

        // Probe fails -> immediately re-opens
        cb.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, cb.getState());
        assertFalse(cb.allowRequest());

        // Advance again -> probe succeeds -> CLOSED
        now.addAndGet(10_500L);
        assertTrue(cb.allowRequest());
        cb.recordSuccess();
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        assertTrue(cb.allowRequest());
    }

    @Test
    void routerRespectsPriorityTiersWeightedRandomAndFailover() {
        ChannelRepository repo = Mockito.mock(ChannelRepository.class);
        Channel primaryHeavy = new Channel(1L, "p-heavy", "MOCK", "mock://ok", "k", "gpt-4o", 10, 90, 1, Instant.now());
        Channel primaryLight = new Channel(2L, "p-light", "MOCK", "mock://ok", "k", "gpt-4o", 10, 10, 1, Instant.now());
        Channel backup = new Channel(3L, "backup", "MOCK", "mock://ok", "k", "gpt-4o", 1, 100, 1, Instant.now());
        Mockito.when(repo.findAllEnabled()).thenReturn(List.of(primaryHeavy, primaryLight, backup));

        GatewayProperties props = new GatewayProperties();
        props.getCircuitBreaker().setFailureThreshold(1);
        AtomicLong now = new AtomicLong(10_000L);
        ChannelRouter router = new ChannelRouter(repo, props, mutableClock(now));

        // High priority tier dominates
        int heavyCount = 0;
        for (int i = 0; i < 100; i++) {
            Channel picked = router.selectChannel("gpt-4o", Set.of()).orElseThrow();
            assertTrue(picked.priority() == 10);
            if (picked.id() == 1L) {
                heavyCount++;
            }
        }
        assertTrue(heavyCount > 70, "Expected 90%-weight channel to be picked predominantly, got " + heavyCount);

        // Trip both priority-10 channels -> fails over to priority-1 backup
        router.recordFailure(1L);
        router.recordFailure(2L);
        Channel fallback = router.selectChannel("gpt-4o", Set.of()).orElseThrow();
        assertEquals(3L, fallback.id());

        // Excluding backup leaves none
        assertTrue(router.selectChannel("gpt-4o", Set.of(3L)).isEmpty());
    }
}
