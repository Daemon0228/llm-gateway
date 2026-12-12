package dev.daemon.gateway.relay;

import dev.daemon.gateway.mapper.ChannelMapper;
import dev.daemon.gateway.metrics.GatewayMetrics;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;

@Component
@EnableConfigurationProperties(RoutingSettings.class)
public final class ChannelSelector {
    private static final long CACHE_TTL = Duration.ofSeconds(30).toNanos();

    private record Capacity(Semaphore all, Semaphore background) {
        Capacity(int max) {
            this(new Semaphore(max), new Semaphore(max / 2));
        }

        boolean acquire(boolean batch) {
            if (batch && !background.tryAcquire()) { return false; }
            if (all.tryAcquire()) { return true; }
            if (batch) { background.release(); }
            return false;
        }

        void release(boolean batch) {
            all.release();
            if (batch) { background.release(); }
        }
    }

    record Selection(Channel channel, CircuitBreaker breaker, CircuitBreaker.Permit permit,
                     Capacity capacity, boolean batch) {
        void complete(CircuitBreaker.Outcome outcome) {
            try { breaker.complete(permit, outcome); }
            finally { capacity.release(batch); }
        }
    }

    private final ConcurrentHashMap<Long, Capacity> capacities = new ConcurrentHashMap<>();
    private final int maxInFlight;

    private record Route(String group, String model) { }
    private record Candidates(long loadedAt, long revision, List<Channel> channels) { }

    private final ChannelMapper mapper;
    private final RoutingSettings settings;
    private final GatewayMetrics metrics;
    private final LongSupplier time;
    private final ConcurrentHashMap<Route, Candidates> routes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final AtomicLong revision = new AtomicLong();

    @Autowired
    ChannelSelector(ChannelMapper mapper, RoutingSettings settings, GatewayMetrics metrics,
                    @Value("${gateway.routing.max-in-flight:128}") int maxInFlight) {
        this(mapper, settings, metrics, System::nanoTime, maxInFlight);
    }

    ChannelSelector(ChannelMapper mapper, RoutingSettings settings, LongSupplier time) {
        this(mapper, settings, GatewayMetrics.noop(), time, 128);
    }

    ChannelSelector(ChannelMapper mapper, RoutingSettings settings, GatewayMetrics metrics, LongSupplier time, int maxInFlight) {
        if (maxInFlight < 1) { throw new IllegalArgumentException("Invalid channel concurrency limit"); }
        this.maxInFlight = maxInFlight;
        this.mapper = mapper;
        this.settings = settings;
        this.metrics = metrics;
        this.time = time;
    }

    Selection select(String group, String model, Set<Long> excluded) {
        return select(group, model, excluded, ThreadLocalRandom.current());
    }

    Selection select(String group, String model, Set<Long> excluded, RandomGenerator random) {
        return select(group, model, excluded, random, false);
    }

    Selection select(String group, String model, Set<Long> excluded, RandomGenerator random, boolean batch) {
        var remaining = new ArrayList<>(candidates(new Route(group, model)));
        remaining.removeIf(channel -> excluded.contains(channel.id()));
        while (!remaining.isEmpty()) {
            var eligible = remaining.stream().filter(channel -> breaker(channel.id()).canAttempt()).toList();
            if (eligible.isEmpty()) { return null; }
            int priority = eligible.getFirst().priority();
            var tier = eligible.stream().takeWhile(channel -> channel.priority() == priority).toList();
            Channel selected = weighted(tier, random);
            var breaker = breaker(selected.id());
            // 饱和只跳过该渠道，不能占用半开探测名额或记为上游失败。
            var capacity = capacities.computeIfAbsent(selected.id(), id -> new Capacity(maxInFlight));
            if (capacity.acquire(batch)) {
                var permit = breaker.tryAcquire();
                if (permit != null) { return new Selection(selected, breaker, permit, capacity, batch); }
                capacity.release(batch);
            }
            remaining.remove(selected);
        }
        return null;
    }

    private static Channel weighted(List<Channel> tier, RandomGenerator random) {
        long total = tier.stream().mapToLong(Channel::weight).sum();
        long draw = random.nextLong(total);
        for (var channel : tier) {
            draw -= channel.weight();
            if (draw < 0) { return channel; }
        }
        throw new IllegalStateException("Invalid channel weights");
    }

    private CircuitBreaker breaker(long channelId) {
        metrics.registerBreakerGauge(channelId, () -> circuitStateCode(channelId));
        return breakers.computeIfAbsent(channelId, id -> new CircuitBreaker(settings, time));
    }

    private List<Channel> candidates(Route route) {
        long now = time.getAsLong();
        long snapshot = revision.get();
        var entry = routes.get(route);
        if (entry != null && entry.revision() == snapshot && now - entry.loadedAt() < CACHE_TTL) {
            return entry.channels();
        }
        // 查询放在 Map 的同步操作外面，避免持着 Map 锁等待数据库。
        var rows = List.copyOf(mapper.findCandidates(route.group(), route.model()));
        for (var channel : rows) {
            metrics.registerBreakerGauge(channel.id(), () -> circuitStateCode(channel.id()));
        }
        routes.put(route, new Candidates(now, snapshot, rows));
        return rows;
    }

    public String circuitState(long channelId) {
        var breaker = breakers.get(channelId);
        return breaker == null ? "CLOSED" : breaker.state().name();
    }

    public int circuitStateCode(long channelId) {
        var breaker = breakers.get(channelId);
        if (breaker == null) { return 0; }
        return switch (breaker.state()) {
            case CLOSED -> 0;
            case HALF_OPEN -> 1;
            case OPEN -> 2;
        };
    }

    public void configurationChanged(long channelId) {
        // 带修订号的快照也能挡住修改提交前已发出、提交后才返回的旧查询。
        revision.incrementAndGet();
        routes.clear();
        breakers.remove(channelId);
        metrics.registerBreakerGauge(channelId, () -> circuitStateCode(channelId));
    }

    @Scheduled(fixedDelay = 30000)
    void evictExpiredRoutes() {
        long now = time.getAsLong();
        routes.entrySet().removeIf(entry -> now - entry.getValue().loadedAt() >= CACHE_TTL);
    }
}
