package dev.daemon.gateway.relay;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("gateway.routing")
public record RoutingSettings(@DefaultValue("10") int window,
                              @DefaultValue("5") int minimumCalls,
                              @DefaultValue("50") int failurePercent,
                              @DefaultValue("5s") Duration cooldown,
                              @DefaultValue("1m") Duration maximumCooldown) {
    public RoutingSettings {
        if (minimumCalls < 1 || window < minimumCalls || failurePercent < 1 || failurePercent > 100
                || cooldown.isZero() || cooldown.isNegative() || maximumCooldown.compareTo(cooldown) < 0) {
            throw new IllegalArgumentException("Invalid circuit breaker settings");
        }
        maximumCooldown.toNanos();
    }
}
