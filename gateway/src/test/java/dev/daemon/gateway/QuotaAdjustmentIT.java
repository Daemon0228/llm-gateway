package dev.daemon.gateway;

import dev.daemon.gateway.billing.ChargeService;
import dev.daemon.gateway.billing.QuotaAdjustmentService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.mapper.TokenMapper;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class QuotaAdjustmentIT extends DatabaseIntegrationSupport {
    @Autowired QuotaAdjustmentService adjustments;
    @Autowired ChargeService charges;
    @Autowired TokenMapper tokens;

    @Test
    void adjustmentPreservesOnlineReservationsAndRecordsTheOperator() {
        var p = tokens.findByHash(identity(null).hash());
        allocate(p.deptAccountId(), 100);
        long id = p.userAccountId();
        allocate(id, 100);
        String request = UUID.randomUUID().toString().replace("-", "");
        charges.reserve(request, p, "mock", 40);
        assertEquals(45, adjustments.adjust(id, 0, -15, "admin-7"));
        var row = jdbc.queryForMap("SELECT * FROM quota_ledger WHERE account_id=? AND type='ADJUST'", id);
        assertEquals("admin-7", row.get("operator"));
        assertNull(row.get("request_id"));
        assertEquals(-15L, row.get("delta_available"));
        assertEquals(0L, row.get("delta_frozen"));
        assertEquals(45L, row.get("balance_after"));
        assertEquals(40L, jdbc.queryForObject("SELECT frozen_quota FROM quota_accounts WHERE id=?", Long.class, id));
        charges.settle(request, 30);
        assertEquals(55L, jdbc.queryForObject("SELECT quota FROM quota_accounts WHERE id=?", Long.class, id));
        assertEquals(55L, jdbc.queryForObject("SELECT SUM(delta_available) FROM quota_ledger WHERE account_id=?", Long.class, id));
    }

    @Test
    void concurrentAdminsUsingOneVersionProduceOneLedgerEntry() throws Exception {
        long id = tokens.findByHash(identity(null).hash()).deptAccountId();
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> attempt(start, id, 30, "alice"));
            var second = pool.submit(() -> attempt(start, id, 50, "bob"));
            assertNotEquals(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
        }
        var row = jdbc.queryForMap("""
                SELECT a.quota,a.version,l.delta_available,l.balance_after,l.operator
                  FROM quota_accounts a JOIN quota_ledger l ON a.id=l.account_id
                 WHERE a.id=? AND l.type='ADJUST'
                """, id);
        assertEquals(1, row.get("version"));
        assertEquals(row.get("operator").equals("alice") ? 30L : 50L, row.get("quota"));
        assertEquals(row.get("quota"), row.get("delta_available"));
        assertEquals(row.get("quota"), row.get("balance_after"));
    }

    private boolean attempt(CyclicBarrier start, long id, long delta, String operator) throws Exception {
        start.await(10, TimeUnit.SECONDS);
        try {
            adjustments.adjust(id, 0, delta, operator);
            return true;
        } catch (GatewayException conflict) {
            assertEquals(409, conflict.status());
            assertEquals("quota_version_conflict", conflict.code());
            return false;
        }
    }

    @Test
    void invalidOperatorDoesNotConsumeTheVersion() {
        long id = tokens.findByHash(identity(null).hash()).userAccountId();
        assertThrows(IllegalArgumentException.class, () -> adjustments.adjust(id, 0, 20, " "));
        assertThrows(IllegalArgumentException.class, () -> adjustments.adjust(id, 0, 20, "x".repeat(65)));
        assertEquals(10, adjustments.adjust(id, 0, 10, "admin"));
    }
}
