package dev.daemon.gateway.relay;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 每渠道实时健康度（EWMA 延迟 + EWMA 错误率），支持空闲时间衰减防慢渠道“饿死不恢复”。
 */
public final class ChannelHealth {
    public record Snapshot(Double ewmaLatencyMs, Double ewmaErrorRate, long samples) { }

    private final double alpha;
    private final double decayHalfLifeNanos;
    private final double errorPenaltyMs;
    private final LongSupplier time;
    private final ReentrantLock lock = new ReentrantLock();
    private double ewmaLatencyMs;
    private double ewmaErrorRate;
    private long samples;
    private long lastUpdatedNanos;

    ChannelHealth(RoutingSettings settings, LongSupplier time) {
        this.alpha = settings.ewmaAlpha();
        this.decayHalfLifeNanos = settings.ewmaDecayHalfLife().toNanos();
        this.errorPenaltyMs = settings.ewmaErrorPenaltyMs();
        this.time = time;
    }

    void record(CircuitBreaker.Outcome outcome, double latencyMs) {
        if (outcome == CircuitBreaker.Outcome.NEUTRAL) { return; }
        long now = time.getAsLong();
        boolean failed = outcome == CircuitBreaker.Outcome.FAILURE;
        double sampleLatency = failed ? Math.max(latencyMs, errorPenaltyMs) : Math.max(1.0, latencyMs);
        double sampleError = failed ? 1.0 : 0.0;
        lock.lock();
        try {
            if (samples == 0) {
                ewmaLatencyMs = sampleLatency;
                ewmaErrorRate = sampleError;
            } else {
                ewmaLatencyMs = alpha * sampleLatency + (1.0 - alpha) * ewmaLatencyMs;
                ewmaErrorRate = alpha * sampleError + (1.0 - alpha) * ewmaErrorRate;
            }
            samples++;
            lastUpdatedNanos = now;
        } finally {
            lock.unlock();
        }
    }

    double decayedLatency(double baselineLatencyMs, long nowNanos) {
        lock.lock();
        try {
            if (samples == 0) { return baselineLatencyMs; }
            double decay = decayFactor(nowNanos);
            return baselineLatencyMs + (ewmaLatencyMs - baselineLatencyMs) * decay;
        } finally {
            lock.unlock();
        }
    }

    double decayedErrorRate(long nowNanos) {
        lock.lock();
        try {
            if (samples == 0) { return 0.0; }
            return ewmaErrorRate * decayFactor(nowNanos);
        } finally {
            lock.unlock();
        }
    }

    double rawLatencyOrBaseline(double defaultBaseline) {
        lock.lock();
        try {
            return samples == 0 ? defaultBaseline : ewmaLatencyMs;
        } finally {
            lock.unlock();
        }
    }

    boolean hasSamples() {
        lock.lock();
        try { return samples > 0; }
        finally { lock.unlock(); }
    }

    public Snapshot snapshot() {
        long now = time.getAsLong();
        lock.lock();
        try {
            if (samples == 0) { return new Snapshot(null, null, 0L); }
            double decay = decayFactor(now);
            // 仅错误率随空闲衰减展示，延迟保留当前观测 EWMA 便于排查历史慢点
            return new Snapshot(round1(ewmaLatencyMs), round4(ewmaErrorRate * decay), samples);
        } finally {
            lock.unlock();
        }
    }

    private double decayFactor(long nowNanos) {
        long idle = Math.max(0L, nowNanos - lastUpdatedNanos);
        if (idle == 0L || decayHalfLifeNanos <= 0.0) { return 1.0; }
        return Math.exp(-Math.log(2.0) * idle / decayHalfLifeNanos);
    }

    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }
    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }
}
