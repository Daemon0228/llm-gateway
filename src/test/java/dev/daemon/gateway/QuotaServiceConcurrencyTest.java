package dev.daemon.gateway;

import dev.daemon.gateway.billing.QuotaRepository;
import dev.daemon.gateway.billing.QuotaService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.model.QuotaReservation;
import dev.daemon.gateway.model.UserAccount;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class QuotaServiceConcurrencyTest {

    @Autowired
    private QuotaRepository quotaRepository;

    @Autowired
    private QuotaService quotaService;

    @Test
    void tccReserveSettleRefundAndIdempotencyWorkCorrectly() {
        UserAccount user = quotaRepository.createUser("tcc-" + UUID.randomUUID(), 10_000L, false);
        String req1 = "req-" + UUID.randomUUID();
        quotaService.reserve(req1, user.id(), 1L, "gpt-4o", 4_000L);

        UserAccount mid = quotaRepository.findUserById(user.id()).orElseThrow();
        assertEquals(6_000L, mid.quotaBalance());
        assertEquals(4_000L, mid.frozenQuota());

        // Actual cost was 1500 -> refund 2500 difference
        quotaService.settle(req1, 1_500L);
        // Duplicate settle must be idempotent no-op
        quotaService.settle(req1, 1_500L);

        UserAccount afterSettle = quotaRepository.findUserById(user.id()).orElseThrow();
        assertEquals(8_500L, afterSettle.quotaBalance());
        assertEquals(0L, afterSettle.frozenQuota());

        // Failed request refunds full frozen amount
        String req2 = "req-" + UUID.randomUUID();
        quotaService.reserve(req2, user.id(), 1L, "gpt-4o", 3_000L);
        quotaService.refund(req2);
        quotaService.refund(req2);

        UserAccount afterRefund = quotaRepository.findUserById(user.id()).orElseThrow();
        assertEquals(8_500L, afterRefund.quotaBalance());
        assertEquals(0L, afterRefund.frozenQuota());
    }

    @Test
    void actualExceedingReservedClampsWithoutNegativeBalance() {
        UserAccount user = quotaRepository.createUser("clamp-" + UUID.randomUUID(), 5_000L, false);
        String req = "req-clamp-" + UUID.randomUUID();
        quotaService.reserve(req, user.id(), 1L, "gpt-4o", 3_000L);
        // Actual cost (9000) exceeds total user balance (2000 remaining + 3000 frozen)
        quotaService.settle(req, 9_000L);

        UserAccount after = quotaRepository.findUserById(user.id()).orElseThrow();
        assertEquals(0L, after.quotaBalance());
        assertEquals(0L, after.frozenQuota());
    }

    @Test
    void unlimitedUserWithZeroBalanceNeverFailsInsufficientQuota() {
        // Reproduces One-API Issue #898
        UserAccount unlimited = quotaRepository.createUser("unlimited-" + UUID.randomUUID(), 0L, true);
        String reqId = "req-" + UUID.randomUUID();
        QuotaReservation res = quotaService.reserve(reqId, unlimited.id(), 1L, "gpt-4o", 50_000L);
        assertEquals(0L, res.reservedQuota());
        quotaService.settle(reqId, 12_345L);

        UserAccount after = quotaRepository.findUserById(unlimited.id()).orElseThrow();
        assertEquals(0L, after.quotaBalance());
        assertEquals(0L, after.frozenQuota());
    }

    @Test
    void insufficientQuotaThrows402() {
        UserAccount poor = quotaRepository.createUser("poor-" + UUID.randomUUID(), 100L, false);
        GatewayException ex = assertThrows(
                GatewayException.class,
                () -> quotaService.reserve("req-" + UUID.randomUUID(), poor.id(), 1L, "gpt-4o", 500L)
        );
        assertEquals(HttpStatus.PAYMENT_REQUIRED, ex.getStatus());
    }

    @Test
    void fiftyThreadConcurrentBillingMaintainsExactQuotaConservation() throws Exception {
        final long initialBalance = 10_000L;
        final long reservePerReq = 1_000L;
        final long actualPerSuccess = 350L;
        UserAccount user = quotaRepository.createUser("conc-" + UUID.randomUUID(), initialBalance, false);

        int threads = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger(0);
        AtomicLong totalBilled = new AtomicLong(0L);

        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int idx = i;
            tasks.add(() -> {
                ready.countDown();
                go.await();
                String reqId = "conc-req-" + idx + "-" + UUID.randomUUID();
                try {
                    quotaService.reserve(reqId, user.id(), 1L, "mock-fast", reservePerReq);
                    if (idx % 3 == 0) {
                        quotaService.refund(reqId);
                    } else {
                        quotaService.settle(reqId, actualPerSuccess);
                        succeeded.incrementAndGet();
                        totalBilled.addAndGet(actualPerSuccess);
                    }
                } catch (GatewayException ex) {
                    // Acceptable under contention or exhaustion: 402 or 409
                    assertTrue(
                            ex.getStatus() == HttpStatus.PAYMENT_REQUIRED || ex.getStatus() == HttpStatus.CONFLICT,
                            "Unexpected error status: " + ex.getStatus()
                    );
                }
                return null;
            });
        }

        List<Future<Void>> futures = new ArrayList<>();
        for (Callable<Void> task : tasks) {
            futures.add(pool.submit(task));
        }
        ready.await();
        go.countDown();
        for (Future<Void> f : futures) {
            f.get();
        }
        pool.shutdown();

        UserAccount finalUser = quotaRepository.findUserById(user.id()).orElseThrow();
        assertTrue(finalUser.quotaBalance() >= 0L, "Balance must never go negative");
        assertEquals(0L, finalUser.frozenQuota(), "Frozen quota must settle to 0");
        assertEquals(initialBalance - totalBilled.get(), finalUser.quotaBalance(), "Exact quota conservation violated");
        assertTrue(succeeded.get() > 0);
    }

    @Test
    void staleReservationSweeperRecoversOrphanedFrozenQuota() {
        UserAccount user = quotaRepository.createUser("sweep-" + UUID.randomUUID(), 5_000L, false);
        String staleReq = "stale-" + UUID.randomUUID();
        quotaService.reserve(staleReq, user.id(), 1L, "gpt-4o", 2_000L);
        quotaRepository.backdateReservationForTest(staleReq, Instant.now().minusSeconds(600));

        int recovered = quotaService.recoverStaleReservations(Instant.now().minusSeconds(300));
        assertTrue(recovered >= 1);

        UserAccount after = quotaRepository.findUserById(user.id()).orElseThrow();
        assertEquals(5_000L, after.quotaBalance());
        assertEquals(0L, after.frozenQuota());
        assertEquals("TIMEOUT_RECOVERED", quotaRepository.findReservation(staleReq).orElseThrow().status());
    }
}
