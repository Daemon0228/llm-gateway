package dev.daemon.gateway;

import dev.daemon.gateway.admin.DepartmentService;
import dev.daemon.gateway.auth.TokenHash;
import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.billing.ChargeService;
import dev.daemon.gateway.billing.LedgerMapper;
import dev.daemon.gateway.billing.ReconcileJob;
import dev.daemon.gateway.billing.ReconcileMapper;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.mapper.DepartmentMapper;
import dev.daemon.gateway.mapper.ReportingMapper;
import dev.daemon.gateway.mapper.TokenMapper;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.context.TestPropertySource;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@TestPropertySource(properties = {
        "gateway.billing.sweep-cron=-",
        "gateway.billing.reconcile-cron=-",
        "gateway.billing.dept-shards=8"
})
class HotDepartmentQuotaIT extends DatabaseIntegrationSupport {
    @Autowired DepartmentService departmentService;
    @Autowired DepartmentMapper departmentMapper;
    @Autowired ChargeService charges;
    @Autowired LedgerMapper ledgerMapper;
    @Autowired TokenMapper tokens;
    @Autowired ReportingMapper reportingMapper;
    @Autowired ReconcileJob reconcileJob;
    @Autowired ReconcileMapper reconcileMapper;
    @Autowired Clock clock;

    @Test
    void oneHundredThreadsAcrossEightShardsExhaustExactBudgetWithHeavySlowPathAndZeroDeadlocks() throws Exception {
        // 先建一部分员工账户（使其 account_id 小于部门子账户），再建 8 分片部门，随后再建一部分员工账户（使其 account_id 大于部门子账户），
        // 覆盖 userAccountId < shardAccountId 与 shardAccountId < userAccountId 两种交错顺序。
        var earlySeed = identity(null);
        var dept = departmentService.createDepartment("hot-dept-" + UUID.randomUUID(), 3_700L, "root-admin");
        var shardIds = ledgerMapper.departmentShards(dept.id());
        assertEquals(8, shardIds.size());
        assertEquals(3_700L, dept.quota());

        var principals = new ArrayList<TokenPrincipal>(16);
        principals.add(attachFundedUser(earlySeed, dept.id(), 50_000L));
        for (int i = 1; i < 16; i++) {
            principals.add(createFundedUserInDepartment(dept.id(), 50_000L));
        }
        assertTrue(principals.getFirst().userAccountId() < shardIds.getFirst());
        assertTrue(principals.getLast().userAccountId() > shardIds.getLast());

        long slowAttemptsBefore = charges.slowPathAttempts();
        long slowRebalancesBefore = charges.slowPathRebalances();
        String deadlockSnapshotBefore = latestDeadlockSection();

        var reservedIds = new ConcurrentLinkedQueue<String>();
        var rejected402 = new AtomicInteger();
        var deadlocks = new AtomicInteger();
        var unexpectedErrors = new AtomicInteger();

        var ready = new CountDownLatch(100);
        var start = new CountDownLatch(1);
        var futures = new ArrayList<Future<?>>(100);
        try (var pool = Executors.newFixedThreadPool(100)) {
            for (int i = 0; i < 100; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(20, TimeUnit.SECONDS));
                    String reqId = randomRequestId();
                    try {
                        charges.reserve(reqId, principals.get(index % principals.size()), "mock", 100L);
                        reservedIds.add(reqId);
                    } catch (DeadlockLoserDataAccessException deadlock) {
                        deadlocks.incrementAndGet();
                    } catch (GatewayException ex) {
                        if (ex.status() == 402 && "insufficient_department_quota".equals(ex.code())) {
                            rejected402.incrementAndGet();
                        } else {
                            unexpectedErrors.incrementAndGet();
                        }
                    } catch (Throwable other) {
                        unexpectedErrors.incrementAndGet();
                    }
                    return null;
                }));
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS));
            start.countDown();
            for (var future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        }

        assertEquals(0, deadlocks.get(), "DeadlockLoserDataAccessException count must be 0");
        assertEquals(0, unexpectedErrors.get(), "Unexpected non-402 errors must be 0");
        assertEquals(deadlockSnapshotBefore, latestDeadlockSection(), "InnoDB must not record any new deadlock");

        assertEquals(37, reservedIds.size());
        assertEquals(63, rejected402.get());
        assertEquals(100, reservedIds.size() + rejected402.get());

        long slowAttemptsDelta = charges.slowPathAttempts() - slowAttemptsBefore;
        long slowRebalancesDelta = charges.slowPathRebalances() - slowRebalancesBefore;
        // 总额 3,700 不是 800 的整数倍，且 63 笔 402 拒绝必然走慢路径，因此必然至少有 1 次慢路径再平衡和 64 次慢路径锁全片；
        // 首次早发再平衡会把各分片零头归并均分，后续快路径可继续承接多笔请求，故不把再平衡次数硬编码为 5。
        assertTrue(slowRebalancesDelta >= 1, "Expected at least 1 slow-path rebalance, got " + slowRebalancesDelta);
        assertTrue(slowAttemptsDelta >= 64, "Expected heavy slow-path attempts (>= 63 rejections + rebalance), got " + slowAttemptsDelta);

        var afterReserve = departmentMapper.findById(dept.id());
        assertEquals(0L, afterReserve.quota());
        assertEquals(3_700L, afterReserve.frozenQuota());
        assertEquals(0L, afterReserve.usedQuota());

        var toSettle = List.copyOf(reservedIds);
        try (var settlePool = Executors.newFixedThreadPool(37)) {
            var settleFutures = new ArrayList<Future<Boolean>>(37);
            for (int i = 0; i < toSettle.size(); i++) {
                int idx = i;
                settleFutures.add(settlePool.submit(() ->
                        charges.settle(toSettle.get(idx), idx % 2 == 0 ? 100L : 80L)));
            }
            for (var f : settleFutures) {
                assertTrue(f.get(30, TimeUnit.SECONDS));
            }
        }

        long expectedUsed = 19 * 100L + 18 * 80L;
        long expectedRemaining = 3_700L - expectedUsed;
        var afterSettle = departmentMapper.findById(dept.id());
        assertEquals(expectedRemaining, afterSettle.quota());
        assertEquals(0L, afterSettle.frozenQuota());
        assertEquals(expectedUsed, afterSettle.usedQuota());
        assertEquals(0L, queryLong("SELECT COUNT(*) FROM quota_accounts WHERE owner_type=1 AND owner_id=? AND quota < 0",
                dept.id()));

        LocalDate today = LocalDate.now(clock);
        assertEquals(0, reconcileJob.reconcile(today));
        assertTrue(reconcileMapper.findByDate(today).isEmpty());
    }

    @Test
    void exactDepartmentTotalSucceedsWhenEverySingleShardHasLessThanPreCharge() {
        // 总额 100 均分到 8 个子账户为 [13,13,13,13,12,12,12,12]，没有任何单个子账户 >= 100。
        var dept = departmentService.createDepartment("frag-dept-" + UUID.randomUUID(), 100L, "root-admin");
        var shardIds = ledgerMapper.departmentShards(dept.id());
        assertEquals(8, shardIds.size());
        for (long shardId : shardIds) {
            long shardQuota = queryLong("SELECT quota FROM quota_accounts WHERE id=?", shardId);
            assertTrue(shardQuota <= 13L);
        }

        var principal = createFundedUserInDepartment(dept.id(), 500L);
        String reqId = randomRequestId();
        charges.reserve(reqId, principal, "mock", 100L);

        var reservedView = departmentMapper.findById(dept.id());
        assertEquals(0L, reservedView.quota());
        assertEquals(100L, reservedView.frozenQuota());
        assertEquals(0L, queryLong(
                "SELECT COALESCE(SUM(delta_available), 0) FROM quota_ledger WHERE operator=?",
                "rebalance:" + reqId));

        String exhaustedReq = randomRequestId();
        var ex = assertThrows(GatewayException.class,
                () -> charges.reserve(exhaustedReq, principal, "mock", 1L));
        assertEquals(402, ex.status());
        assertEquals("insufficient_department_quota", ex.code());

        assertTrue(charges.settle(reqId, 85L));
        var settledView = departmentMapper.findById(dept.id());
        assertEquals(15L, settledView.quota());
        assertEquals(0L, settledView.frozenQuota());
        assertEquals(85L, settledView.usedQuota());

        // 验证管理台流水查询跨任意分片仍能取回部门、个人、Key 三级共 6 条流水。
        var userLedger = reportingMapper.ledger(principal.userId(), reqId, null, null, 20);
        assertEquals(6, userLedger.size());
        assertEquals(3, userLedger.stream().map(ReportingMapper.Ledger::ownerType).distinct().count());

        LocalDate today = LocalDate.now(clock);
        assertEquals(0, reconcileJob.reconcile(today));
    }

    @Test
    void duplicateRequestIdInSlowPathRollsBackRebalanceWithoutChangingShardsOrLedger() {
        // 总额 240 拆成 8 个子账户各 30；首次预扣 100 走慢路径成功后，剩余 140 被均分为每片 17~18（仍全部 < 100），
        // 确保同一个 requestId 第二次预扣 100 时必然再次进入慢路径执行 REBALANCE 后才撞上 billing_records 主键冲突。
        var dept = departmentService.createDepartment("dup-slow-" + UUID.randomUUID(), 240L, "root-admin");
        var principal = createFundedUserInDepartment(dept.id(), 1_000L);
        String dupReq = randomRequestId();

        charges.reserve(dupReq, principal, "mock", 100L);

        List<Map<String, Object>> snapshotBefore = jdbc.queryForList(
                "SELECT id, quota, frozen_quota, used_quota FROM quota_accounts WHERE owner_type=1 AND owner_id=? ORDER BY id",
                dept.id());
        long rebalanceRowsBefore = queryLong("SELECT COUNT(*) FROM quota_ledger WHERE type='REBALANCE'");
        long committedRebalancesBefore = charges.slowPathRebalances();

        assertThrows(DuplicateKeyException.class,
                () -> charges.reserve(dupReq, principal, "mock", 100L));

        List<Map<String, Object>> snapshotAfter = jdbc.queryForList(
                "SELECT id, quota, frozen_quota, used_quota FROM quota_accounts WHERE owner_type=1 AND owner_id=? ORDER BY id",
                dept.id());
        assertEquals(snapshotBefore, snapshotAfter);
        assertEquals(rebalanceRowsBefore, queryLong("SELECT COUNT(*) FROM quota_ledger WHERE type='REBALANCE'"));
        assertEquals(committedRebalancesBefore, charges.slowPathRebalances());

        assertTrue(charges.settle(dupReq, 90L));
        assertEquals(0, reconcileJob.reconcile(LocalDate.now(clock)));
    }

    @Test
    void budgetReductionShavesPositivePeaksWithoutNegativeShardsAndSplitsOverflowWhenNegative() {
        var dept = departmentService.createDepartment("reduce-dept-" + UUID.randomUUID(), 800L, "root-admin");
        var shards = ledgerMapper.departmentShards(dept.id());
        var principal = createFundedUserInDepartment(dept.id(), 2_000L);

        // 先消费两笔不同的 100 微元请求，使部分子账户降至 0，其余子账户仍为 100，部门剩余总额 600。
        String r1 = randomRequestId();
        charges.reserve(r1, principal, "mock", 100L);
        charges.settle(r1, 100L);
        String r2 = randomRequestId();
        charges.reserve(r2, principal, "mock", 100L);
        charges.settle(r2, 100L);
        assertEquals(600L, departmentMapper.findById(dept.id()).quota());

        // 场景 1：调减 450 后部门总可用仍为 +150，任何子账户都不得被扣成负数。
        var afterPositiveReduce = departmentService.adjustDepartmentQuota(dept.id(), 0, -450L, "root-admin");
        assertEquals(150L, afterPositiveReduce.quota());
        assertEquals(1, afterPositiveReduce.version());
        for (long shardId : shards) {
            long q = queryLong("SELECT quota FROM quota_accounts WHERE id=?", shardId);
            int v = jdbc.queryForObject("SELECT version FROM quota_accounts WHERE id=?", Integer.class, shardId);
            assertTrue(q >= 0L, "Shard balance must remain non-negative when department total >= 0, got " + q);
            assertEquals(1, v);
        }

        // 场景 2：再调减 195（超过全部正余额 150 共 45 微元），全部正余额清零后按 8 分片均摊 -45（5 片 -6、3 片 -5）。
        var afterNegativeOverflow = departmentService.adjustDepartmentQuota(dept.id(), 1, -195L, "root-admin");
        assertEquals(-45L, afterNegativeOverflow.quota());
        assertEquals(2, afterNegativeOverflow.version());
        assertEquals(5L, queryLong(
                "SELECT COUNT(*) FROM quota_accounts WHERE owner_type=1 AND owner_id=? AND quota=-6", dept.id()));
        assertEquals(3L, queryLong(
                "SELECT COUNT(*) FROM quota_accounts WHERE owner_type=1 AND owner_id=? AND quota=-5", dept.id()));

        var conflict = assertThrows(GatewayException.class,
                () -> departmentService.adjustDepartmentQuota(dept.id(), 1, 100L, "root-admin"));
        assertEquals(409, conflict.status());

        assertEquals(0, reconcileJob.reconcile(LocalDate.now(clock)));
    }

    private TokenPrincipal createFundedUserInDepartment(long deptId, long quota) {
        return attachFundedUser(identity(null), deptId, quota);
    }

    private TokenPrincipal attachFundedUser(Identity raw, long targetDeptId, long quota) {
        long oldDept = raw.department();
        long oldDeptAccount = queryLong("SELECT account_id FROM departments WHERE id=?", oldDept);
        jdbc.update("UPDATE users SET dept_id=? WHERE id=?", targetDeptId, raw.user());
        jdbc.update("DELETE FROM departments WHERE id=?", oldDept);
        jdbc.update("DELETE FROM quota_accounts WHERE id=?", oldDeptAccount);
        long keyAccount = insert("INSERT INTO quota_accounts (owner_type, owner_id) VALUES (3, ?)", raw.token());
        jdbc.update("UPDATE tokens SET account_id=? WHERE id=?", keyAccount, raw.token());
        allocate(queryLong("SELECT account_id FROM users WHERE id=?", raw.user()), quota);
        allocate(keyAccount, quota);
        return tokens.findByHash(raw.hash());
    }

    private String latestDeadlockSection() throws Exception {
        try (var conn = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("SHOW ENGINE INNODB STATUS")) {
            if (!rs.next()) { return ""; }
            String status = rs.getString("Status");
            int start = status.indexOf("LATEST DETECTED DEADLOCK");
            if (start < 0) { return ""; }
            int end = status.indexOf("TRANSACTIONS", start);
            return end > start ? status.substring(start, end) : status.substring(start);
        }
    }

    private long queryLong(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private static String randomRequestId() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
