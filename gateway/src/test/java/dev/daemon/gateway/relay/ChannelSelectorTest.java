package dev.daemon.gateway.relay;

import dev.daemon.gateway.mapper.ChannelMapper;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static dev.daemon.gateway.relay.CircuitBreaker.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;

class ChannelSelectorTest {
    private final AtomicLong time = new AtomicLong();
    private final StubMapper mapper = new StubMapper();
    private final ChannelSelector selector = new ChannelSelector(mapper,
            new RoutingSettings(4, 1, 50, Duration.ofSeconds(5), Duration.ofSeconds(60)), time::get);

    @Test
    void tenThousandDrawsMatchFiveThreeTwoWithinTwoPercentagePoints() {
        mapper.channels = List.of(channel(1, 7, 5), channel(2, 7, 3), channel(3, 7, 2), channel(4, 1, 999));
        int[] counts = new int[4];
        var random = new Random(20261207);
        for (int i = 0; i < 10000; i++) {
            var selected = selector.select("default", "mock", Set.of(), random);
            counts[(int) selected.channel().id() - 1]++;
            selected.complete(SUCCESS);
        }
        System.out.printf("M5_WEIGHTED draws=10000 seed=20261207 counts=%d,%d,%d fallback=%d%n",
                counts[0], counts[1], counts[2], counts[3]);
        assertEquals(5000, counts[0], 200);
        assertEquals(3000, counts[1], 200);
        assertEquals(2000, counts[2], 200);
        assertEquals(0, counts[3]);
        assertEquals(1, mapper.reads);
    }

    @Test
    void oneSelectedProbeDoesNotConsumeAnotherCandidatesProbe() {
        mapper.channels = List.of(channel(1, 7, 1), channel(2, 7, 1), channel(3, 1, 1));
        selector.select("default", "mock", Set.of(2L)).complete(FAILURE);
        selector.select("default", "mock", Set.of(1L)).complete(FAILURE);
        assertEquals(3, selector.select("default", "mock", Set.of()).channel().id());
        time.set(Duration.ofSeconds(5).toNanos());
        var first = selector.select("default", "mock", Set.of());
        var second = selector.select("default", "mock", Set.of());
        assertNotEquals(first.channel().id(), second.channel().id());
        assertNotEquals(3, first.channel().id());
        assertNotEquals(3, second.channel().id());
        assertEquals(3, selector.select("default", "mock", Set.of()).channel().id());
    }

    @Test
    void cachesByGroupAndModelAndReloadsExpiredCandidates() {
        mapper.channels = List.of(channel(1, 1, 1));
        assertEquals(1, selector.select("default", "mock", Set.of()).channel().id());
        mapper.channels = List.of(channel(2, 1, 1));
        assertEquals(2, selector.select("other", "mock", Set.of()).channel().id());
        assertEquals(2, selector.select("default", "other", Set.of()).channel().id());
        assertEquals(1, selector.select("default", "mock", Set.of()).channel().id());
        time.set(Duration.ofSeconds(30).toNanos());
        assertEquals(2, selector.select("default", "mock", Set.of()).channel().id());
        assertEquals(4, mapper.reads);
    }

    @Test
    void saturatedChannelSkipsToBackupAndBatchLeavesRoomForInteractiveRequests() {
        mapper.channels = List.of(channel(1, 10, 1), channel(2, 1, 1));
        var limited = new ChannelSelector(mapper,
                new RoutingSettings(4, 1, 50, Duration.ofSeconds(5), Duration.ofSeconds(60)),
                dev.daemon.gateway.metrics.GatewayMetrics.noop(), time::get, 2);
        var batch = limited.select("default", "mock", Set.of(), new Random(), true);
        assertEquals(1, batch.channel().id());
        assertNull(limited.select("default", "mock", Set.of(2L), new Random(), true));
        var live = limited.select("default", "mock", Set.of());
        assertEquals(1, live.channel().id());
        limited.configurationChanged(1);
        var backup = limited.select("default", "mock", Set.of());
        assertEquals(2, backup.channel().id());
        assertNull(limited.select("default", "mock", Set.of(2L)));
        assertEquals("CLOSED", limited.circuitState(1));
        batch.complete(NEUTRAL);
        live.complete(SUCCESS);
        backup.complete(SUCCESS);
        var next = limited.select("default", "mock", Set.of(), new Random(), true);
        assertEquals(1, next.channel().id());
        next.complete(SUCCESS);
    }

    private Channel channel(long id, int priority, int weight) {
        return new Channel(id, null, null, priority, weight);
    }

    private static final class StubMapper implements ChannelMapper {
        private List<Channel> channels;
        private int reads;

        @Override
        public List<Channel> findCandidates(String group, String model) {
            reads++;
            return channels;
        }

        @Override
        public List<String> availableModels(String group) { return List.of(); }
    }
}
