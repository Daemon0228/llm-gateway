package dev.daemon.gateway;

import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.billing.ChargeService;
import dev.daemon.gateway.billing.SweepJob;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.mapper.TokenMapper;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.*;

@TestPropertySource(properties = "gateway.billing.sweep-cron=-")
class ChargeIT extends DatabaseIntegrationSupport {
    @Autowired ChargeService charges;
    @Autowired TokenMapper tokens;
    @Autowired SweepJob sweep;

    @Test
    void sameBudgetAsLegacyHasNoVersionConflicts() throws Exception {
        runShared(10000);
    }

    @Test
    void oneHundredThreadsExhaustExactlyTheAffordableQuota() throws Exception {
        runShared(3700);
    }

    private void runShared(int budget) throws Exception {
        assertEquals("REPEATABLE-READ", jdbc.queryForObject("SELECT @@transaction_isolation", String.class));
        var p = funded(budget);
        var reserved = new ConcurrentLinkedQueue<String>();
        int count = parallel(100, i -> {
            String id = request();
            try {
                charges.reserve(id, p, "mock", 100);
                reserved.add(id);
                return true;
            } catch (GatewayException ex) {
                assertEquals(402, ex.status());
                return false;
            }
        });
        assertEquals(budget / 100, count);
        for (long account : ids(p)) { check(account, 0, budget, 0); }
        assertEquals(count, number("SELECT COUNT(*) FROM billing_records WHERE token_id=? AND status=1", p.tokenId()));
        var requests = List.copyOf(reserved);
        assertEquals(count, parallel(count, i -> charges.settle(requests.get(i), 100)));
        for (long account : ids(p)) { check(account, 0, 0, budget); }
        assertEquals(count, number("SELECT COUNT(*) FROM billing_records WHERE token_id=?", p.tokenId()));
        assertEquals(count, number("""
                SELECT COUNT(*) FROM (
                    SELECT b.request_id FROM billing_records b JOIN quota_ledger l USING(request_id)
                     WHERE b.token_id=? AND b.status=2 AND b.pre_charged=100 AND b.actual_cost=100
                     GROUP BY b.request_id HAVING COUNT(*)=6 AND COUNT(DISTINCT l.account_id)=3
                       AND SUM(l.type='RESERVE')=3 AND SUM(l.type='SETTLE')=3
                ) matched
                """, p.tokenId()));
        long rows = number("""
                SELECT COUNT(*) FROM quota_ledger l JOIN billing_records b USING(request_id) WHERE b.token_id=?
                """, p.tokenId());
        assertEquals(count * 6L, rows);
        System.out.printf("M2 threads=100 initial=%d pre=100 success=%d 402=%d 409=0 remaining=0 frozen=0 bills=%d ledger=%d%n",
                budget, count, 100-count, count, rows);
    }

    @Test
    void duplicateReservationCannotFreezeOrAppendAgain() {
        var p = funded(100);
        String id = request();
        charges.reserve(id, p, "mock", 40);
        assertThrows(DuplicateKeyException.class, () -> charges.reserve(id, p, "mock", 40));
        for (long aid : ids(p)) { check(aid, 60, 40, 0); }
        assertEquals(3, number("SELECT COUNT(*) FROM quota_ledger WHERE request_id=?", id));
    }

    @Test
    void freeModelCanSettleWithoutAnArtificialMinimum() {
        var p = funded(0);
        String id = request();
        charges.reserve(id, p, "mock", 0);
        assertTrue(charges.settle(id, 0));
        for (long aid : ids(p)) { check(aid, 0, 0, 0); }
        assertEquals(3, number("SELECT COUNT(*) FROM quota_ledger WHERE request_id=? AND type='SETTLE'", id));
    }

    @Test
    void departmentRunsOutBeforeIndividual() {
        var p = funded(100);
        allocate(p.userAccountId(), 500);
        allocate(p.tokenAccountId(), 500);
        String first = request();
        charges.reserve(first, p, "mock", 100);
        charges.settle(first, 100);
        assertInsufficient(p, "department");
        check(p.userAccountId(), 500, 0, 100);
        check(p.tokenAccountId(), 500, 0, 100);
    }

    @Test
    void individualAndKeyShortagesRollBackEarlierAccounts() {
        var p = funded(0);
        allocate(p.deptAccountId(), 100);
        assertInsufficient(p, "user");
        allocate(p.userAccountId(), 100);
        assertInsufficient(p, "key");
        check(p.deptAccountId(), 100, 0, 0);
        check(p.userAccountId(), 100, 0, 0);
    }

    private void assertInsufficient(TokenPrincipal p, String level) {
        String id = request();
        var ex = assertThrows(GatewayException.class, () -> charges.reserve(id, p, "mock", 1));
        assertEquals(402, ex.status());
        assertEquals("insufficient_" + level + "_quota", ex.code());
        assertEquals(0, number("SELECT COUNT(*) FROM billing_records WHERE request_id=?", id));
        assertEquals(0, number("SELECT COUNT(*) FROM quota_ledger WHERE request_id=?", id));
    }

    @Test
    void multipleUsersInOneDepartmentCompleteWithoutDeadlocks() throws Exception {
        var people = new ArrayList<TokenPrincipal>();
        var earlier = identity(null);
        var shared = funded(10000);
        for (int i = 0; i < 10; i++) {
            var person = i == 0 ? earlier : identity(null);
            jdbc.update("UPDATE users SET dept_id=? WHERE id=?", shared.deptId(), person.user());
            long key = insert("INSERT INTO quota_accounts(owner_type,owner_id) VALUES(3,?)", person.token());
            jdbc.update("UPDATE tokens SET account_id=? WHERE id=?", key, person.token());
            var p = tokens.findByHash(person.hash());
            allocate(p.userAccountId(), 1000);
            allocate(key, 1000);
            people.add(p);
        }
        assertTrue(people.getFirst().userAccountId() < shared.deptAccountId());
        assertEquals(100, parallel(100, i -> {
            String id = request();
            charges.reserve(id, people.get(i % 10), "mock", 100);
            return charges.settle(id, 75);
        }));
        check(shared.deptAccountId(), 2500, 0, 7500);
        for (var person : people) {
            check(person.userAccountId(), 250, 0, 750);
            check(person.tokenAccountId(), 250, 0, 750);
        }
        System.out.println("M2 department users=10 requests=100 settled=100 deadlock_errors=0");
    }

    @Test
    void sameRequestSettlesOnlyOnceEvenWithConcurrentRelease() throws Exception {
        var p = funded(100);
        String id = request();
        charges.reserve(id, p, "mock", 80);
        assertTrue(charges.settle(id, 40));
        assertFalse(charges.settle(id, 70));
        assertFalse(charges.release(id));
        for (long aid : ids(p)) { check(aid, 60, 0, 40); }
        String race = request();
        charges.reserve(race, p, "mock", 50);
        assertEquals(1, parallel(20, i -> i % 2 == 0 ? charges.settle(race, 20) : charges.release(race)));
        long cost = number("SELECT actual_cost FROM billing_records WHERE request_id=?", race);
        assertTrue(cost == 0 || cost == 20);
        for (long aid : ids(p)) { check(aid, 60-cost, 0, 40+cost); }
        assertEquals(6, number("SELECT COUNT(*) FROM quota_ledger WHERE request_id=?", race));
    }

    @Test
    void lastLedgerInsertFailureRollsBackReservationAndSettlement() {
        var p = funded(100);
        String id = request();
        // 预置最后一个账户的唯一键冲突，让前两条真实流水已经执行后才触发数据库异常。
        conflict(p, id, "RESERVE");
        assertThrows(DuplicateKeyException.class, () -> charges.reserve(id, p, "mock", 60));
        assertEquals(0, number("SELECT COUNT(*) FROM billing_records WHERE request_id=?", id));
        assertEquals(1, number("SELECT COUNT(*) FROM quota_ledger WHERE request_id=?", id));
        for (long aid : ids(p)) { check(aid, 100, 0, 0); }
        String next = request();
        charges.reserve(next, p, "mock", 60);
        conflict(p, next, "SETTLE");
        assertThrows(DuplicateKeyException.class, () -> charges.settle(next, 45));
        assertEquals(1, number("SELECT status FROM billing_records WHERE request_id=?", next));
        assertEquals(4, number("SELECT COUNT(*) FROM quota_ledger WHERE request_id=?", next));
        for (long aid : ids(p)) { check(aid, 40, 60, 0); }
    }

    @Test
    void overspendIsNotClampedAndUsesOriginalAccounts() {
        var p = funded(100);
        String id = request();
        charges.reserve(id, p, "mock", 90);
        jdbc.update("UPDATE tokens SET account_id=NULL WHERE id=?", p.tokenId());
        charges.settle(id, 120);
        for (long aid : ids(p)) { check(aid, -20, 0, 120); }
    }

    @Test
    void sweepRefundsOnlyStalePendingAndIsolatesFailures() {
        var p = funded(300);
        String bad = "0" + request().substring(1);
        String old = "f" + request().substring(1);
        String fresh = request();
        for (var id : List.of(bad, old, fresh)) { charges.reserve(id, p, "mock", 100); }
        jdbc.update("UPDATE billing_records SET created_at=NOW()-INTERVAL 11 MINUTE WHERE request_id IN (?,?)", old, bad);
        conflict(p, bad, "RELEASE");
        sweep.sweep();
        sweep.sweep();
        assertEquals(3, number("SELECT status FROM billing_records WHERE request_id=?", old));
        assertFalse(charges.settle(old, 75));
        assertEquals(1, number("SELECT status FROM billing_records WHERE request_id=?", fresh));
        assertEquals(1, number("SELECT status FROM billing_records WHERE request_id=?", bad));
        for (long aid : ids(p)) { check(aid, 100, 200, 0); }
    }

    private void conflict(TokenPrincipal p, String id, String type) {
        jdbc.update("""
                INSERT INTO quota_ledger(account_id,request_id,type,delta_available,delta_frozen,balance_after)
                VALUES (?,?,?,0,0,0)
                """, p.tokenAccountId(), id, type);
    }

    private TokenPrincipal funded(long value) {
        var identity = identity(null);
        long key = insert("INSERT INTO quota_accounts(owner_type,owner_id) VALUES(3,?)", identity.token());
        jdbc.update("UPDATE tokens SET account_id=? WHERE id=?", key, identity.token());
        var principal = tokens.findByHash(identity.hash());
        for (long id : ids(principal)) { allocate(id, value); }
        return principal;
    }

    private List<Long> ids(TokenPrincipal p) {
        return List.of(p.deptAccountId(), p.userAccountId(), p.tokenAccountId());
    }

    private void check(long account, long available, long frozen, long used) {
        assertEquals(available, number("SELECT quota FROM quota_accounts WHERE id=?", account));
        assertEquals(frozen, number("SELECT frozen_quota FROM quota_accounts WHERE id=?", account));
        assertEquals(used, number("SELECT used_quota FROM quota_accounts WHERE id=?", account));
        assertEquals(available, number("SELECT SUM(delta_available) FROM quota_ledger WHERE account_id=?", account));
        assertEquals(frozen, number("SELECT SUM(delta_frozen) FROM quota_ledger WHERE account_id=?", account));
    }

    private long number(String sql, Object arg) { return jdbc.queryForObject(sql, Long.class, arg); }
    private String request() { return UUID.randomUUID().toString().replace("-", ""); }

    private int parallel(int size, IntFunction<Boolean> task) throws Exception {
        var ready = new CountDownLatch(size);
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<Boolean>>();
        try (var pool = Executors.newFixedThreadPool(size)) {
            for (int i = 0; i < size; i++) {
                int index = i;
                results.add(pool.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(20, TimeUnit.SECONDS));
                    return task.apply(index);
                }));
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS));
            start.countDown();
            int count = 0;
            for (var result : results) { if (result.get(60, TimeUnit.SECONDS)) { count++; } }
            return count;
        }
    }
}
