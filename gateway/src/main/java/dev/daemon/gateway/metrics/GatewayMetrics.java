package dev.daemon.gateway.metrics;

import dev.daemon.gateway.billing.BillingMapper;
import dev.daemon.gateway.billing.ChargeService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

@Component
public class GatewayMetrics {
    private final MeterRegistry registry;
    private final BillingMapper billingMapper;
    private final Counter rpmRejected;
    private final Counter tpmRejected;
    private final AtomicLong pendingBills = new AtomicLong();
    private final AtomicLong outboxBacklog = new AtomicLong();
    private final AtomicLong dlqMessages = new AtomicLong();
    private final ConcurrentHashMap<Long, IntSupplier> registeredBreakers = new ConcurrentHashMap<>();
    private volatile LongSupplier outboxBacklogSupplier;
    private volatile LongSupplier dlqMessagesSupplier;

    @Autowired
    public GatewayMetrics(MeterRegistry registry, BillingMapper billingMapper, ChargeService chargeService) {
        this.registry = registry;
        this.billingMapper = billingMapper;
        this.rpmRejected = Counter.builder("gateway.ratelimit.rejected")
                .description("Requests rejected by sliding-window rate limiter")
                .tag("kind", "rpm")
                .register(registry);
        this.tpmRejected = Counter.builder("gateway.ratelimit.rejected")
                .description("Requests rejected by sliding-window rate limiter")
                .tag("kind", "tpm")
                .register(registry);
        Gauge.builder("gateway.billing.pending", pendingBills, AtomicLong::get)
                .description("Number of in-flight PENDING billing records")
                .register(registry);
        Gauge.builder("gateway.outbox.backlog", outboxBacklog, AtomicLong::get)
                .description("Number of unsent batch outbox events")
                .register(registry);
        Gauge.builder("gateway.dlq.messages", dlqMessages, AtomicLong::get)
                .description("Number of messages waiting in batch dead-letter queue")
                .register(registry);
        if (chargeService != null) {
            chargeService.setPendingListener(delta ->
                    pendingBills.updateAndGet(current -> Math.max(0L, current + delta)));
            FunctionCounter.builder("gateway.billing.shard.reservations", chargeService, ChargeService::fastPathReservations)
                    .description("Department shard reservation path counter")
                    .tag("path", "fast")
                    .register(registry);
            FunctionCounter.builder("gateway.billing.shard.reservations", chargeService, ChargeService::slowPathAttempts)
                    .description("Department shard reservation path counter")
                    .tag("path", "slow_attempt")
                    .register(registry);
            FunctionCounter.builder("gateway.billing.shard.reservations", chargeService, ChargeService::slowPathRebalances)
                    .description("Department shard reservation path counter")
                    .tag("path", "slow_rebalance")
                    .register(registry);
        }
    }

    public static GatewayMetrics noop() {
        return new GatewayMetrics(new SimpleMeterRegistry(), null, null);
    }

    public void recordRateLimitRejected(String kind) {
        if ("tpm".equals(kind)) {
            tpmRejected.increment();
        } else {
            rpmRejected.increment();
        }
    }

    public void recordRequest(String safeModel, Long channelId, int status, long durationNanos, Integer ttftMs) {
        String modelTag = (safeModel == null || safeModel.isBlank()) ? "unknown" : safeModel;
        String channelTag = channelId == null ? "none" : Long.toString(channelId);
        String statusTag = Integer.toString(status);
        Counter.builder("gateway.requests")
                .description("Total gateway chat completion requests")
                .tags("model", modelTag, "channel", channelTag, "status", statusTag)
                .register(registry)
                .increment();
        Timer.builder("gateway.request.duration")
                .description("End-to-end gateway request duration")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(5))
                .maximumExpectedValue(Duration.ofSeconds(35))
                .tags("model", modelTag, "channel", channelTag)
                .register(registry)
                .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
        if (ttftMs != null && ttftMs >= 0) {
            Timer.builder("gateway.ttft")
                    .description("Time to first token from upstream")
                    .publishPercentileHistogram()
                    .minimumExpectedValue(Duration.ofMillis(5))
                    .maximumExpectedValue(Duration.ofSeconds(35))
                    .tags("model", modelTag, "channel", channelTag)
                    .register(registry)
                    .record(ttftMs, TimeUnit.MILLISECONDS);
        }
    }

    public void recordUpstreamError(long channelId, String reason) {
        Counter.builder("gateway.upstream.errors")
                .description("Upstream invocation errors by channel and reason")
                .tags("channel", Long.toString(channelId), "reason", reason)
                .register(registry)
                .increment();
    }

    public void registerBreakerGauge(long channelId, IntSupplier stateSupplier) {
        if (registeredBreakers.putIfAbsent(channelId, stateSupplier) == null) {
            Gauge.builder("gateway.breaker.state", stateSupplier, IntSupplier::getAsInt)
                    .description("Channel circuit breaker state (0=CLOSED, 1=HALF_OPEN, 2=OPEN)")
                    .strongReference(true)
                    .tag("channel", Long.toString(channelId))
                    .register(registry);
        }
    }

    public void setOutboxBacklogSupplier(LongSupplier supplier) {
        this.outboxBacklogSupplier = supplier;
    }

    public void setDlqMessagesSupplier(LongSupplier supplier) {
        this.dlqMessagesSupplier = supplier;
    }

    @Scheduled(fixedDelayString = "${gateway.metrics.refresh-ms:5000}")
    public void refreshGauges() {
        if (billingMapper != null) {
            try {
                pendingBills.set(billingMapper.countPending());
            } catch (DataAccessException ignored) {
                // 数据库短暂故障时不中断指标抓取，保留最近观测值。
            }
        }
        var outbox = outboxBacklogSupplier;
        if (outbox != null) {
            try {
                outboxBacklog.set(Math.max(0L, outbox.getAsLong()));
            } catch (RuntimeException ignored) { }
        }
        var dlq = dlqMessagesSupplier;
        if (dlq != null) {
            try {
                dlqMessages.set(Math.max(0L, dlq.getAsLong()));
            } catch (RuntimeException ignored) { }
        }
    }
}
