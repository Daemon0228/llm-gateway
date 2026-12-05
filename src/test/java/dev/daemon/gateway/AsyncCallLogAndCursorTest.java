package dev.daemon.gateway;

import dev.daemon.gateway.billing.QuotaRepository;
import dev.daemon.gateway.config.GatewayProperties;
import dev.daemon.gateway.logging.AsyncCallLogService;
import dev.daemon.gateway.logging.CallLogRepository;
import dev.daemon.gateway.model.CallLogEntry;
import dev.daemon.gateway.model.CursorPage;
import dev.daemon.gateway.model.UsageAnalyticsSummary;
import dev.daemon.gateway.model.UserAccount;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class AsyncCallLogAndCursorTest {

    @Autowired
    private QuotaRepository quotaRepository;

    @Autowired
    private CallLogRepository callLogRepository;

    @Autowired
    private AsyncCallLogService asyncCallLogService;

    @Test
    void cursorPaginationAndSqlUsageAggregationReturnExactResults() {
        UserAccount user = quotaRepository.createUser("loguser-" + UUID.randomUUID(), 100_000L, false);
        Instant base = Instant.now().minusSeconds(120);

        for (int i = 0; i < 7; i++) {
            String model = (i % 2 == 0) ? "gpt-4o" : "deepseek-chat";
            asyncCallLogService.enqueue(new CallLogEntry(
                    null,
                    "log-req-" + i + "-" + UUID.randomUUID(),
                    user.id(),
                    1L,
                    1L,
                    model,
                    false,
                    100,
                    50,
                    0,
                    20,
                    500L,
                    42L,
                    200,
                    null,
                    base.plusSeconds(i)
            ));
        }
        // Background flusher may have already persisted part of the batch; flushNow drains the rest
        asyncCallLogService.flushNow();
        assertEquals(0, asyncCallLogService.getPendingCount());

        // Paginate 3 + 3 + 1 with zero duplicates or gaps
        Set<Long> seenIds = new HashSet<>();
        CursorPage<CallLogEntry> p1 = callLogRepository.findByUserCursor(user.id(), null, 3);
        assertEquals(3, p1.items().size());
        assertTrue(p1.hasMore());
        p1.items().forEach(e -> seenIds.add(e.id()));

        CursorPage<CallLogEntry> p2 = callLogRepository.findByUserCursor(user.id(), p1.nextCursor(), 3);
        assertEquals(3, p2.items().size());
        assertTrue(p2.hasMore());
        p2.items().forEach(e -> seenIds.add(e.id()));

        CursorPage<CallLogEntry> p3 = callLogRepository.findByUserCursor(user.id(), p2.nextCursor(), 3);
        assertEquals(1, p3.items().size());
        assertFalse(p3.hasMore());
        p3.items().forEach(e -> seenIds.add(e.id()));

        assertEquals(7, seenIds.size());

        // Verify SQL aggregation
        UsageAnalyticsSummary summary = callLogRepository.aggregateUsage(
                user.id(),
                Instant.now().minus(1, ChronoUnit.DAYS),
                Instant.now().plus(1, ChronoUnit.DAYS)
        );
        assertEquals(7L, summary.totalCalls());
        assertEquals(700L, summary.totalPromptTokens());
        assertEquals(350L, summary.totalCachedPromptTokens());
        assertEquals(3500L, summary.totalCostQuota());
        assertEquals(0.5, summary.cacheHitRate(), 0.0001);
        assertEquals(2, summary.byModel().size());
    }

    @Test
    void boundedQueueAppliesBackpressureAndCountsDrops() {
        GatewayProperties props = new GatewayProperties();
        props.getLogging().setQueueCapacity(2);
        AsyncCallLogService tinyLogger = new AsyncCallLogService(callLogRepository, props);

        CallLogEntry dummy = new CallLogEntry(null, "r1", 1L, 1L, 1L, "m", false, 1, 0, 0, 1, 1L, 1L, 200, null, Instant.now());
        assertTrue(tinyLogger.enqueue(dummy));
        assertTrue(tinyLogger.enqueue(dummy));
        assertFalse(tinyLogger.enqueue(dummy));
        assertEquals(1L, tinyLogger.getDroppedCount());
    }
}
