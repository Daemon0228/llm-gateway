package dev.daemon.gateway.log;

import dev.daemon.gateway.mapper.UpstreamAttemptMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;

@Service
public class UpstreamAttemptService {
    private static final Logger LOG = LoggerFactory.getLogger(UpstreamAttemptService.class);
    private final UpstreamAttemptMapper mapper;
    private final TransactionTemplate tx;
    private final Clock clock;

    public UpstreamAttemptService(UpstreamAttemptMapper mapper, PlatformTransactionManager transactions, Clock clock) {
        this.mapper = mapper;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void recordDispatching(String attemptId, String requestId, String traceId, int attemptNo,
                                  long channelId, String model, String protocol, boolean stream) {
        LocalDateTime now = LocalDateTime.now(clock);
        tx.executeWithoutResult(status ->
                mapper.insertDispatching(attemptId, requestId, normalizeTrace(traceId), attemptNo,
                        channelId, truncate(model, 64), truncate(protocol, 16), stream, now));
    }

    public void recordFinished(String attemptId, UpstreamAttemptStatus status, Integer httpStatus, String errorType,
                               String upstreamRequestId, int promptTokens, int completionTokens, int cachedTokens,
                               long estimatedCost, Integer ttftMs, int latencyMs) {
        LocalDateTime now = LocalDateTime.now(clock);
        try {
            tx.executeWithoutResult(txStatus -> mapper.finish(attemptId, status.name(), httpStatus,
                    truncate(errorType, 48), truncate(upstreamRequestId, 128), promptTokens, completionTokens,
                    cachedTokens, estimatedCost, ttftMs, latencyMs, now));
        } catch (RuntimeException failure) {
            LOG.error("Failed to finalize upstream attempt; attemptId={} status={} cause={}",
                    attemptId, status, failure.getClass().getSimpleName());
        }
    }

    private static String normalizeTrace(String traceId) {
        return traceId != null && traceId.matches("[0-9a-f]{32}") ? traceId : null;
    }

    private static String truncate(String value, int max) {
        if (value == null) { return null; }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
