package dev.daemon.gateway.relay;

import dev.daemon.gateway.mapper.ChannelMapper;
import dev.daemon.gateway.metrics.GatewayMetrics;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static dev.daemon.gateway.relay.CircuitBreaker.Outcome.FAILURE;
import static dev.daemon.gateway.relay.CircuitBreaker.Outcome.SUCCESS;
import static org.junit.jupiter.api.Assertions.*;

class EwmaRoutingTest {
    @Test
    void ewmaShiftsTrafficAwayFromSlowDegradedChannelAndRecoversWhenChannelHeals() {
        var staticResult = simulate("static");
        var ewmaResult = simulate("ewma");

        System.out.printf("EWMA_AB_COMPARE static: degradeMean=%.1fms p99=%.0fms slowShare=%.1f%% | "
                        + "ewma: degradeMean=%.1fms p99=%.0fms slowShare=%.1f%% recoverTailShare=%.1f%%%n",
                staticResult.degradeMeanMs, staticResult.degradeP99Ms, staticResult.degradeSlowShare * 100,
                ewmaResult.degradeMeanMs, ewmaResult.degradeP99Ms, ewmaResult.degradeSlowShare * 100,
                ewmaResult.recoverTailSlowShare * 100);

        // 1. 静态路由在亚健康（1200ms 但 200 OK 未熔断）下仍分流约 50%
        assertEquals(0.50, staticResult.degradeSlowShare, 0.08);
        // 2. EWMA 自适应路由显著避开慢渠道，平均延迟显著低于静态路由
        assertTrue(ewmaResult.degradeSlowShare < 0.25, "Expected EWMA slow share < 25%, got " + ewmaResult.degradeSlowShare);
        assertTrue(ewmaResult.degradeMeanMs < staticResult.degradeMeanMs - 250.0,
                "Expected EWMA mean latency significantly lower than static");
        // 3. 保底探针确保慢渠道未被彻底饿死（仍保留 >= 5% 探针流量）
        assertTrue(ewmaResult.degradeSlowShare >= 0.05, "Expected floor probe traffic >= 5%, got " + ewmaResult.degradeSlowShare);
        // 4. 慢渠道恢复为 200ms 后，EWMA 自动重新发现并恢复接近均衡的分流比例
        assertTrue(ewmaResult.recoverTailSlowShare > 0.35,
                "Expected EWMA to recover traffic share > 35% after heal, got " + ewmaResult.recoverTailSlowShare);
    }

    @Test
    void idleTimeDecayPullsStaleLatencyAndErrorRateBackTowardBaseline() {
        var clock = new AtomicLong(0L);
        var settings = new RoutingSettings(10, 5, 50, Duration.ofSeconds(5), Duration.ofSeconds(60),
                "ewma", 0.5, Duration.ofSeconds(15), 0.05, 2000.0);
        var health = new ChannelHealth(settings, clock::get);

        for (int i = 0; i < 6; i++) {
            health.record(FAILURE, 1200.0);
        }
        assertTrue(health.decayedLatency(200.0, clock.get()) > 1500.0);
        assertTrue(health.decayedErrorRate(clock.get()) > 0.9);

        // 空闲 60 秒（4 个半衰期），衰减因子 = 2^-4 = 0.0625
        clock.addAndGet(Duration.ofSeconds(60).toNanos());
        assertTrue(health.decayedLatency(200.0, clock.get()) < 350.0);
        assertTrue(health.decayedErrorRate(clock.get()) < 0.10);
    }

    @Test
    void transientErrorsBelowBreakerThresholdStillPenalizeChannelWeight() {
        var clock = new AtomicLong(0L);
        var mapper = new FixedMapper(List.of(new Channel(1, null, null, 10, 1), new Channel(2, null, null, 10, 1)));
        var settings = new RoutingSettings(20, 10, 80, Duration.ofSeconds(5), Duration.ofSeconds(60),
                "ewma", 0.3, Duration.ofSeconds(15), 0.05, 2000.0);
        var selector = new ChannelSelector(mapper, settings, GatewayMetrics.noop(), clock::get, 128);
        var rng = new Random(42);

        // 预热：渠道 1 有 40% 瞬时错误（未达 80% 熔断阈值），渠道 2 全部成功
        for (int i = 0; i < 20; i++) {
            var s1 = selector.select("default", "m", Set.of(2L), rng);
            s1.complete(i % 5 < 2 ? FAILURE : SUCCESS, 200.0);
            var s2 = selector.select("default", "m", Set.of(1L), rng);
            s2.complete(SUCCESS, 200.0);
        }

        int ch1Count = 0;
        for (int i = 0; i < 400; i++) {
            var sel = selector.select("default", "m", Set.of(), rng);
            if (sel.channel().id() == 1L) { ch1Count++; }
            sel.complete(SUCCESS, 200.0);
        }
        assertTrue(ch1Count < 160, "Expected error-penalized channel 1 to receive < 40% initially, got " + ch1Count);
    }

    private SimResult simulate(String strategy) {
        var clock = new AtomicLong(0L);
        var mapper = new FixedMapper(List.of(
                new Channel(1, null, null, 10, 1),
                new Channel(2, null, null, 10, 1)));
        var settings = new RoutingSettings(10, 5, 50, Duration.ofSeconds(5), Duration.ofSeconds(60),
                strategy, 0.25, Duration.ofSeconds(15), 0.05, 2000.0);
        var selector = new ChannelSelector(mapper, settings, GatewayMetrics.noop(), clock::get, 128);
        var rng = new Random(20261219);

        // Phase 1: 双渠道均 200ms 预热
        for (int i = 0; i < 100; i++) {
            clock.addAndGet(Duration.ofMillis(50).toNanos());
            var sel = selector.select("default", "m", Set.of(), rng);
            sel.complete(SUCCESS, 200.0);
        }

        // Phase 2: 渠道 1 亚健康退化至 1200ms（仍 200 OK），渠道 2 保持 200ms
        int degradeTotal = 400;
        int degradeSlow = 0;
        double[] latencies = new double[degradeTotal];
        for (int i = 0; i < degradeTotal; i++) {
            clock.addAndGet(Duration.ofMillis(50).toNanos());
            var sel = selector.select("default", "m", Set.of(), rng);
            double lat = sel.channel().id() == 1L ? 1200.0 : 200.0;
            if (sel.channel().id() == 1L) { degradeSlow++; }
            latencies[i] = lat;
            sel.complete(SUCCESS, lat);
        }

        // Phase 3: 渠道 1 恢复至 200ms，观察后半段 200 次请求的流量回流
        int recoverTailSlow = 0;
        for (int i = 0; i < 400; i++) {
            clock.addAndGet(Duration.ofMillis(100).toNanos());
            var sel = selector.select("default", "m", Set.of(), rng);
            if (i >= 200 && sel.channel().id() == 1L) { recoverTailSlow++; }
            sel.complete(SUCCESS, 200.0);
        }

        Arrays.sort(latencies);
        double mean = Arrays.stream(latencies).average().orElse(0.0);
        double p99 = latencies[(int) Math.ceil(degradeTotal * 0.99) - 1];
        return new SimResult(mean, p99, (double) degradeSlow / degradeTotal, (double) recoverTailSlow / 200.0);
    }

    private record SimResult(double degradeMeanMs, double degradeP99Ms,
                             double degradeSlowShare, double recoverTailSlowShare) { }

    private static final class FixedMapper implements ChannelMapper {
        private final List<Channel> channels;
        private FixedMapper(List<Channel> channels) { this.channels = channels; }
        @Override public List<Channel> findCandidates(String group, String model) { return channels; }
        @Override public List<String> availableModels(String group) { return List.of("m"); }
    }
}
