package dev.daemon.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gateway")
public class GatewayProperties {

    private final Ratelimit ratelimit = new Ratelimit();
    private final CircuitBreakerConfig circuitBreaker = new CircuitBreakerConfig();
    private final Billing billing = new Billing();
    private final Logging logging = new Logging();
    private final Upstream upstream = new Upstream();

    public Ratelimit getRatelimit() {
        return ratelimit;
    }

    public CircuitBreakerConfig getCircuitBreaker() {
        return circuitBreaker;
    }

    public Billing getBilling() {
        return billing;
    }

    public Logging getLogging() {
        return logging;
    }

    public Upstream getUpstream() {
        return upstream;
    }

    public enum RedisFallbackPolicy {
        FAIL_OPEN,
        FAIL_CLOSED
    }

    public static class Ratelimit {
        private String backend = "memory";
        private RedisFallbackPolicy redisFallback = RedisFallbackPolicy.FAIL_OPEN;
        private long windowMs = 60_000L;

        public String getBackend() {
            return backend;
        }

        public void setBackend(String backend) {
            this.backend = backend;
        }

        public RedisFallbackPolicy getRedisFallback() {
            return redisFallback;
        }

        public void setRedisFallback(RedisFallbackPolicy redisFallback) {
            this.redisFallback = redisFallback;
        }

        public long getWindowMs() {
            return windowMs;
        }

        public void setWindowMs(long windowMs) {
            this.windowMs = windowMs;
        }
    }

    public static class CircuitBreakerConfig {
        private int failureThreshold = 3;
        private long openDurationMs = 30_000L;
        private int halfOpenProbes = 1;

        public int getFailureThreshold() {
            return failureThreshold;
        }

        public void setFailureThreshold(int failureThreshold) {
            this.failureThreshold = failureThreshold;
        }

        public long getOpenDurationMs() {
            return openDurationMs;
        }

        public void setOpenDurationMs(long openDurationMs) {
            this.openDurationMs = openDurationMs;
        }

        public int getHalfOpenProbes() {
            return halfOpenProbes;
        }

        public void setHalfOpenProbes(int halfOpenProbes) {
            this.halfOpenProbes = halfOpenProbes;
        }
    }

    public static class Billing {
        private long reservationTimeoutSec = 300L;
        private long sweepIntervalMs = 60_000L;

        public long getReservationTimeoutSec() {
            return reservationTimeoutSec;
        }

        public void setReservationTimeoutSec(long reservationTimeoutSec) {
            this.reservationTimeoutSec = reservationTimeoutSec;
        }

        public long getSweepIntervalMs() {
            return sweepIntervalMs;
        }

        public void setSweepIntervalMs(long sweepIntervalMs) {
            this.sweepIntervalMs = sweepIntervalMs;
        }
    }

    public static class Logging {
        private int queueCapacity = 4096;
        private int batchSize = 100;
        private long flushIntervalMs = 500L;

        public int getQueueCapacity() {
            return queueCapacity;
        }

        public void setQueueCapacity(int queueCapacity) {
            this.queueCapacity = queueCapacity;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public long getFlushIntervalMs() {
            return flushIntervalMs;
        }

        public void setFlushIntervalMs(long flushIntervalMs) {
            this.flushIntervalMs = flushIntervalMs;
        }
    }

    public static class Upstream {
        private long connectTimeoutMs = 3000L;
        private long requestTimeoutMs = 30_000L;

        public long getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(long connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public long getRequestTimeoutMs() {
            return requestTimeoutMs;
        }

        public void setRequestTimeoutMs(long requestTimeoutMs) {
            this.requestTimeoutMs = requestTimeoutMs;
        }
    }
}
