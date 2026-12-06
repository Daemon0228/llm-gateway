package dev.daemon.gateway;

import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.billing.ChargeService;
import dev.daemon.gateway.billing.QuotaAdjustmentService;
import dev.daemon.gateway.billing.ReconcileDiff;
import dev.daemon.gateway.billing.ReconcileJob;
import dev.daemon.gateway.billing.ReconcileMapper;
import dev.daemon.gateway.mapper.TokenMapper;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@TestPropertySource(properties = {
        "gateway.billing.sweep-cron=-",
        "gateway.billing.reconcile-cron=-"
})
class ReconcileIT extends DatabaseIntegrationSupport {
    @Autowired ReconcileJob reconcileJob;
    @Autowired ReconcileMapper reconcileMapper;
    @Autowired ChargeService charges;
    @Autowired QuotaAdjustmentService adjustments;
    @Autowired TokenMapper tokens;
    @Autowired Clock clock;

    @BeforeEach
    void cleanDatabase() {
        jdbc.update("DELETE FROM reconcile_diffs");
        jdbc.update("DELETE FROM quota_ledger");
        jdbc.update("DELETE FROM billing_records");
        jdbc.update("DELETE FROM tokens");
        jdbc.update("DELETE FROM users");
        jdbc.update("DELETE FROM departments");
        jdbc.update("DELETE FROM quota_accounts");
    }

    @Test
    void cleanMultiLevelOperationsProduceZeroDiffs() {
        var first = fundedWithKeyAccount(1_000);
        var second = attachUserToDepartment(first.deptId());
        allocate(second.userAccountId(), 1_000);

        String settledUnder = requestId();
        charges.reserve(settledUnder, first, "mock", 200);
        charges.settle(settledUnder, 125);

        String settledExact = requestId();
        charges.reserve(settledExact, second, "mock", 150);
        charges.settle(settledExact, 150);

        String released = requestId();
        charges.reserve(released, first, "mock", 100);
        charges.release(released);

        String overspent = requestId();
        charges.reserve(overspent, first, "mock", 80);
        charges.settle(overspent, 110);

        String activePending = requestId();
        charges.reserve(activePending, second, "mock", 90);

        adjustments.adjust(first.userAccountId(), 0, 300, "admin");

        LocalDate today = LocalDate.now(clock);
        assertEquals(0, reconcileJob.reconcile(today));
        assertTrue(reconcileMapper.findByDate(today).isEmpty());
    }

    @Test
    void corruptedAvailableBalanceIsRecordedWithoutMutatingAccountAndIsIdempotent() {
        var p = fundedWithKeyAccount(500);
        String req = requestId();
        charges.reserve(req, p, "mock", 120);
        charges.settle(req, 80);
        // 预期余额为 420；直接篡改数据库模拟绕过流水的脏写。
        jdbc.update("UPDATE quota_accounts SET quota = 999 WHERE id = ?", p.userAccountId());
        long ledgerRowsBefore = count("SELECT COUNT(*) FROM quota_ledger");

        LocalDate today = LocalDate.now(clock);
        assertEquals(1, reconcileJob.reconcile(today));

        List<ReconcileDiff> firstRun = reconcileMapper.findByDate(today);
        assertEquals(1, firstRun.size());
        ReconcileDiff diff = firstRun.getFirst();
        assertEquals(p.userAccountId(), diff.accountId());
        assertEquals("AVAILABLE_MISMATCH", diff.kind());
        assertEquals(420L, diff.expected());
        assertEquals(999L, diff.actual());
        assertEquals(0, diff.status());

        // 对账只报告，不能自动回写余额或追加流水。
        assertEquals(999L, count("SELECT quota FROM quota_accounts WHERE id = ?", p.userAccountId()));
        assertEquals(ledgerRowsBefore, count("SELECT COUNT(*) FROM quota_ledger"));

        // 同一天重复运行不会产生重复记录，也不会抛唯一键冲突。
        assertEquals(1, reconcileJob.reconcile(today));
        assertEquals(1, reconcileMapper.findByDate(today).size());
        assertEquals(diff.id(), reconcileMapper.findByDate(today).getFirst().id());
    }

    @Test
    void detectsFrozenMismatchAgainstBothLedgerAndPendingBills() {
        var first = fundedWithKeyAccount(500);
        String r1 = requestId();
        charges.reserve(r1, first, "mock", 100);
        jdbc.update("UPDATE quota_accounts SET frozen_quota = 40 WHERE id = ?", first.tokenAccountId());

        var second = fundedWithKeyAccount(500);
        String r2 = requestId();
        charges.reserve(r2, second, "mock", 130);
        // 冻结余额与流水一致（均为 130），但账单被直接改成了已结算，PENDING 账单汇总变为 0。
        jdbc.update("UPDATE billing_records SET status = 2, actual_cost = 130, settled_at = NOW(3) WHERE request_id = ?", r2);

        LocalDate today = LocalDate.now(clock);
        reconcileJob.reconcile(today);
        List<ReconcileDiff> diffs = reconcileMapper.findByDate(today);

        var ledgerMismatch = diffs.stream()
                .filter(d -> d.accountId() == first.tokenAccountId() && d.kind().equals("FROZEN_MISMATCH"))
                .findFirst()
                .orElseThrow();
        assertEquals(100L, ledgerMismatch.expected());
        assertEquals(40L, ledgerMismatch.actual());

        for (long accountId : List.of(second.deptAccountId(), second.userAccountId(), second.tokenAccountId())) {
            var pendingMismatch = diffs.stream()
                    .filter(d -> d.accountId() == accountId && d.kind().equals("FROZEN_MISMATCH"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(0L, pendingMismatch.expected());
            assertEquals(130L, pendingMismatch.actual());
        }
    }

    @Test
    void detectsStalePendingOlderThanTenMinutesAndLeavesCompensationToSweepJob() {
        var staleUser = fundedWithKeyAccount(500);
        String staleReq = requestId();
        charges.reserve(staleReq, staleUser, "mock", 110);
        jdbc.update("UPDATE billing_records SET created_at = NOW(3) - INTERVAL 11 MINUTE WHERE request_id = ?", staleReq);

        var freshUser = fundedWithKeyAccount(500);
        String freshReq = requestId();
        charges.reserve(freshReq, freshUser, "mock", 90);

        LocalDate today = LocalDate.now(clock);
        assertEquals(3, reconcileJob.reconcile(today));
        List<ReconcileDiff> diffs = reconcileMapper.findByDate(today);
        assertEquals(3, diffs.size());
        for (long accountId : List.of(staleUser.deptAccountId(), staleUser.userAccountId(), staleUser.tokenAccountId())) {
            var staleDiff = diffs.stream()
                    .filter(d -> d.accountId() == accountId && d.kind().equals("STALE_PENDING"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(0L, staleDiff.expected());
            assertEquals(110L, staleDiff.actual());
        }
        assertEquals(1L, count("SELECT status FROM billing_records WHERE request_id = ?", staleReq));
    }

    @Test
    void detectsCrossLevelDepartmentAndUserSettleDiscrepancy() {
        var first = fundedWithKeyAccount(1_000);
        var second = attachUserToDepartment(first.deptId());
        allocate(second.userAccountId(), 1_000);

        // 第一笔：预扣 100、实扣 75（delta_available = +25, delta_frozen = -100）
        String r1 = requestId();
        charges.reserve(r1, first, "mock", 100);
        charges.settle(r1, 75);

        // 第二笔：预扣 100、实扣 100（delta_available = 0, delta_frozen = -100）
        String r2 = requestId();
        charges.reserve(r2, second, "mock", 100);
        charges.settle(r2, 100);

        LocalDate today = LocalDate.now(clock);
        assertEquals(0, reconcileJob.reconcile(today));

        // 给部门账户单独补一条余额自洽的 SETTLE 流水，使单账户余额和冻结都对得上，唯独跨级结算总额不一致。
        jdbc.update("UPDATE quota_accounts SET quota = quota - 50, used_quota = used_quota + 50 WHERE id = ?",
                first.deptAccountId());
        jdbc.update("""
                INSERT INTO quota_ledger(account_id, request_id, type, delta_available, delta_frozen, balance_after)
                SELECT id, ?, 'SETTLE', -50, 0, quota FROM quota_accounts WHERE id = ?
                """, requestId(), first.deptAccountId());

        assertEquals(1, reconcileJob.reconcile(today));
        var crossDiff = reconcileMapper.findByDate(today).getFirst();
        assertEquals("DEPT_SETTLE_MISMATCH", crossDiff.kind());
        assertEquals(first.deptAccountId(), crossDiff.accountId());
        assertEquals(175L, crossDiff.expected());
        assertEquals(225L, crossDiff.actual());
    }

    private TokenPrincipal fundedWithKeyAccount(long budget) {
        var id = identity(null);
        long keyAccount = insert("INSERT INTO quota_accounts(owner_type, owner_id) VALUES (3, ?)", id.token());
        jdbc.update("UPDATE tokens SET account_id = ? WHERE id = ?", keyAccount, id.token());
        var principal = tokens.findByHash(id.hash());
        allocate(principal.deptAccountId(), budget);
        allocate(principal.userAccountId(), budget);
        allocate(principal.tokenAccountId(), budget);
        return principal;
    }

    private TokenPrincipal attachUserToDepartment(long deptId) {
        var id = identity(null);
        long oldDept = id.department();
        long oldDeptAccount = count("SELECT account_id FROM departments WHERE id = ?", oldDept);
        jdbc.update("UPDATE users SET dept_id = ? WHERE id = ?", deptId, id.user());
        jdbc.update("DELETE FROM departments WHERE id = ?", oldDept);
        jdbc.update("DELETE FROM quota_accounts WHERE id = ?", oldDeptAccount);
        return tokens.findByHash(id.hash());
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String requestId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
