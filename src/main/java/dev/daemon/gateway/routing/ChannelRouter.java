package dev.daemon.gateway.routing;

import dev.daemon.gateway.config.GatewayProperties;
import dev.daemon.gateway.model.Channel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Priority-tiered weighted random router backed by per-channel 3-state circuit breakers.
 */
@Service
public class ChannelRouter {

    private final ChannelRepository channelRepository;
    private final GatewayProperties properties;
    private final Clock clock;
    private final ConcurrentHashMap<Long, CircuitBreaker> breakers = new ConcurrentHashMap<>();

    @Autowired
    public ChannelRouter(ChannelRepository channelRepository, GatewayProperties properties) {
        this(channelRepository, properties, Clock.systemUTC());
    }

    public ChannelRouter(ChannelRepository channelRepository, GatewayProperties properties, Clock clock) {
        this.channelRepository = channelRepository;
        this.properties = properties;
        this.clock = clock;
    }

    public Optional<Channel> selectChannel(String model, Set<Long> excludedChannelIds) {
        List<Channel> candidates = channelRepository.findAllEnabled().stream()
                .filter(c -> c.supportsModel(model))
                .filter(c -> excludedChannelIds == null || !excludedChannelIds.contains(c.id()))
                .sorted(Comparator.comparingInt(Channel::priority).reversed())
                .toList();

        if (candidates.isEmpty()) {
            return Optional.empty();
        }

        // Group by descending priority tier; pick weighted random within highest healthy tier
        int idx = 0;
        while (idx < candidates.size()) {
            int tierPriority = candidates.get(idx).priority();
            List<Channel> healthyInTier = new ArrayList<>();
            while (idx < candidates.size() && candidates.get(idx).priority() == tierPriority) {
                Channel ch = candidates.get(idx);
                if (breakerFor(ch.id()).allowRequest()) {
                    healthyInTier.add(ch);
                }
                idx++;
            }
            if (!healthyInTier.isEmpty()) {
                return Optional.of(pickWeighted(healthyInTier));
            }
        }
        return Optional.empty();
    }

    public void recordSuccess(long channelId) {
        breakerFor(channelId).recordSuccess();
    }

    public void recordFailure(long channelId) {
        breakerFor(channelId).recordFailure();
    }

    public CircuitBreaker.State getBreakerState(long channelId) {
        return breakerFor(channelId).getState();
    }

    public CircuitBreaker breakerFor(long channelId) {
        return breakers.computeIfAbsent(channelId, ignored -> {
            GatewayProperties.CircuitBreakerConfig cfg = properties.getCircuitBreaker();
            return new CircuitBreaker(
                    cfg.getFailureThreshold(),
                    cfg.getOpenDurationMs(),
                    cfg.getHalfOpenProbes(),
                    clock
            );
        });
    }

    private Channel pickWeighted(List<Channel> tier) {
        if (tier.size() == 1) {
            return tier.get(0);
        }
        int totalWeight = tier.stream().mapToInt(c -> Math.max(1, c.weight())).sum();
        int r = ThreadLocalRandom.current().nextInt(totalWeight);
        int cumulative = 0;
        for (Channel ch : tier) {
            cumulative += Math.max(1, ch.weight());
            if (r < cumulative) {
                return ch;
            }
        }
        return tier.get(tier.size() - 1);
    }
}
