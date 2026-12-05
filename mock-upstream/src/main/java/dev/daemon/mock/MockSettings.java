package dev.daemon.mock;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "mock")
public record MockSettings(long delayMs, double errorRate, long streamIntervalMs, int streamChunks, boolean omitUsage) {
    public MockSettings {
        if (delayMs < 0 || streamIntervalMs < 0 || streamChunks < 1 || !Double.isFinite(errorRate) || errorRate < 0 || errorRate > 1) {
            throw new IllegalArgumentException("Mock delays must be nonnegative; error rate must be between 0 and 1");
        }
    }
}
