package dev.daemon.gateway.relay;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("gateway.routing")
public record RoutingSettings(@DefaultValue("10") int window,
                              @DefaultValue("5") int minimumCalls,
                              @DefaultValue("50") int failurePercent,
                              @DefaultValue("5s") Duration cooldown,
                              @DefaultValue("1m") Duration maximumCooldown,
                              @DefaultValue("ewma") String strategy,
                              @DefaultValue("0.25") double ewmaAlpha,
                              @DefaultValue("15s") Duration ewmaDecayHalfLife,
                              @DefaultValue("0.05") double ewmaMinWeightRatio,
                              @DefaultValue("2000") double ewmaErrorPenaltyMs) {
    public RoutingSettings(int window, int minimumCalls, int failurePercent,
                           Duration cooldown, Duration maximumCooldown) {
        this(window, minimumCalls, failurePercent, cooldown, maximumCooldown,
                "ewma", 0.25, Duration.ofSeconds(15), 0.05, 2000.0);
    }

    @ConstructorBinding
    public RoutingSettings {
        if (minimumCalls < 1 || window < minimumCalls || failurePercent < 1 || failurePercent > 100
                || cooldown.isZero() || cooldown.isNegative() || maximumCooldown.compareTo(cooldown) < 0) {
            throw new IllegalArgumentException("Invalid circuit breaker settings");
        }
        if (strategy == null || (!"static".equalsIgnoreCase(strategy) && !"ewma".equalsIgnoreCase(strategy))) {
            throw new IllegalArgumentException("Invalid routing strategy: " + strategy);
        }
        if (ewmaAlpha <= 0.0 || ewmaAlpha > 1.0 || ewmaDecayHalfLife == null || ewmaDecayHalfLife.isZero()
                || ewmaDecayHalfLife.isNegative() || ewmaMinWeightRatio <= 0.0 || ewmaMinWeightRatio > 1.0
                || ewmaErrorPenaltyMs <= 0.0) {
            throw new IllegalArgumentException("Invalid EWMA routing settings");
        }
        maximumCooldown.toNanos();
    }

    public boolean adaptive() {
        return "ewma".equalsIgnoreCase(strategy);
    }
}
