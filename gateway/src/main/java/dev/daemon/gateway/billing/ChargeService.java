package dev.daemon.gateway.billing;

import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.config.GatewayException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;

@Service
public class ChargeService {
    private static final Logger LOG = LoggerFactory.getLogger(ChargeService.class);
    private final LedgerMapper ledger;
    private final BillingMapper bills;
    private final TransactionTemplate tx;
    private final ConcurrentHashMap<Long, List<Long>> shardCache = new ConcurrentHashMap<>();
    private final AtomicLong fastPathReservations = new AtomicLong();
    private final AtomicLong slowPathAttempts = new AtomicLong();
    private final AtomicLong slowPathRebalances = new AtomicLong();
    private volatile LongConsumer pendingListener = delta -> {};

    public ChargeService(LedgerMapper ledger, BillingMapper bills, PlatformTransactionManager transactions) {
        this.ledger = ledger;
        this.bills = bills;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void reserve(String requestId, TokenPrincipal principal, String model, long pre) {
        if (pre < 0) { throw new IllegalArgumentException("Negative reservation"); }
        var shards = shardsFor(principal);
        int k = shards.size();
        int h = requestId.hashCode();
        int targetIdx = Math.floorMod(h ^ (h >>> 16), k);
        long targetShardId = shards.get(targetIdx);
        var fastAccounts = targetAccountsById(targetShardId, principal);

        Boolean fastCommitted = tx.execute(status -> {
            for (var account : fastAccounts.entrySet()) {
                if (ledger.reserve(account.getKey(), pre) != 1) {
                    String level = account.getValue();
                    if (level.equals("department") && k > 1) {
                        // 快路径失败必须先回滚释放可能已持有的更小 account_id 行锁，再开新事务按升序加锁，避免逆序死锁。
                        status.setRollbackOnly();
                        return Boolean.FALSE;
                    }
                    throw new GatewayException(402, "insufficient_" + level + "_quota",
                            "Insufficient " + level + " quota");
                }
            }
            bills.pending(requestId, principal, model, pre);
            // 已持有全部参与账户的主键行锁，单条 INSERT...SELECT 同时读取本事务最新余额并写完三级流水，缩短热点锁持有窗口。
            if (ledger.appendAll(fastAccounts.keySet(), requestId, "RESERVE", -pre, pre) != fastAccounts.size()) {
                throw new IllegalStateException("Incomplete reservation ledger");
            }
            return Boolean.TRUE;
        });

        if (Boolean.TRUE.equals(fastCommitted)) {
            fastPathReservations.incrementAndGet();
            pendingListener.accept(1L);
            return;
        }
        rebalanceAndReserve(requestId, principal, model, pre, shards, targetIdx, fastAccounts);
        pendingListener.accept(1L);
    }

    private void rebalanceAndReserve(String requestId,
                                     TokenPrincipal principal,
                                     String model,
                                     long pre,
                                     List<Long> shards,
                                     int targetIdx,
                                     Map<Long, String> fastAccounts) {
        slowPathAttempts.incrementAndGet();
        int k = shards.size();
        Boolean didRebalance = tx.execute(status -> {
            var allIds = new TreeSet<Long>(shards);
            allIds.add(principal.userAccountId());
            if (principal.tokenAccountId() != null) {
                allIds.add(principal.tokenAccountId());
            }
            int expectedTotal = k + (principal.tokenAccountId() == null ? 1 : 2);
            if (allIds.size() != expectedTotal) {
                throw new GatewayException(503, "invalid_quota_accounts", "Invalid quota configuration");
            }
            var locked = new HashMap<Long, LedgerMapper.LockedAccount>(allIds.size() * 2);
            // 按 account_id 升序逐行执行主键等值 FOR UPDATE（只加记录锁，不加间隙锁），保持全局一致的防死锁加锁顺序。
            for (long id : allIds) {
                var row = ledger.lockAccount(id);
                if (row == null) {
                    throw new GatewayException(503, "invalid_quota_accounts", "Quota account does not exist");
                }
                locked.put(id, row);
            }

            long deptTotal = 0;
            for (long shardId : shards) {
                deptTotal = Math.addExact(deptTotal, locked.get(shardId).quota());
            }
            for (var entry : fastAccounts.entrySet()) {
                String level = entry.getValue();
                long available = level.equals("department") ? deptTotal : locked.get(entry.getKey()).quota();
                if (available < pre) {
                    throw new GatewayException(402, "insufficient_" + level + "_quota",
                            "Insufficient " + level + " quota");
                }
            }

            long remainder = Math.subtractExact(deptTotal, pre);
            long base = remainder / k;
            int extra = (int) (remainder % k);
            var desiredByAccountId = new TreeMap<Long, Long>();
            for (int i = 0; i < k; i++) {
                long desired = base + (i < extra ? 1L : 0L) + (i == targetIdx ? pre : 0L);
                desiredByAccountId.put(shards.get(i), desired);
            }

            String operator = "rebalance:" + requestId;
            boolean rebalanced = false;
            for (var entry : desiredByAccountId.entrySet()) {
                long shardId = entry.getKey();
                long desired = entry.getValue();
                long current = locked.get(shardId).quota();
                long delta = Math.subtractExact(desired, current);
                if (delta != 0) {
                    if (ledger.updateQuota(shardId, desired) != 1) {
                        throw new IllegalStateException("Missing department shard during rebalance");
                    }
                    ledger.appendRebalance(shardId, delta, desired, operator);
                    rebalanced = true;
                }
            }

            // REBALANCE 与 billing_records 插入必须在同一事务内，依赖 request_id 主键唯一约束拦截重复请求并整事务回滚。
            for (var account : fastAccounts.entrySet()) {
                if (ledger.reserve(account.getKey(), pre) != 1) {
                    String level = account.getValue();
                    throw new GatewayException(402, "insufficient_" + level + "_quota",
                            "Insufficient " + level + " quota");
                }
            }
            bills.pending(requestId, principal, model, pre);
            if (ledger.appendAll(fastAccounts.keySet(), requestId, "RESERVE", -pre, pre) != fastAccounts.size()) {
                throw new IllegalStateException("Incomplete reservation ledger");
            }
            return rebalanced;
        });

        if (Boolean.TRUE.equals(didRebalance)) {
            slowPathRebalances.incrementAndGet();
        }
    }

    private List<Long> shardsFor(TokenPrincipal principal) {
        // V2 迁移不自动拆分存量部门，运行期间已建部门的子账户数 k 不会改变；校验首分片主键以兼容测试清库重建。
        var cached = shardCache.get(principal.deptId());
        if (cached != null && !cached.isEmpty() && cached.getFirst() == principal.deptAccountId()) {
            return cached;
        }
        var loaded = ledger.departmentShards(principal.deptId());
        if (loaded == null || loaded.isEmpty()) {
            throw new GatewayException(503, "invalid_quota_accounts", "Department quota account does not exist");
        }
        var immutable = List.copyOf(loaded);
        if (immutable.getFirst() == principal.deptAccountId()) {
            shardCache.put(principal.deptId(), immutable);
        }
        return immutable;
    }

    private Map<Long, String> targetAccountsById(long deptShardAccountId, TokenPrincipal principal) {
        // 部门子账户、个人、Key 的创建次序并不固定，所有写入路径统一按主键升序加锁。
        var accounts = new TreeMap<Long, String>();
        accounts.put(deptShardAccountId, "department");
        accounts.put(principal.userAccountId(), "user");
        if (principal.tokenAccountId() != null) { accounts.put(principal.tokenAccountId(), "key"); }
        if (accounts.size() != (principal.tokenAccountId() == null ? 2 : 3)) {
            throw new GatewayException(503, "invalid_quota_accounts", "Invalid quota configuration");
        }
        return accounts;
    }

    @Transactional
    public boolean settle(String requestId, long cost) {
        if (cost < 0) { throw new IllegalArgumentException("Negative cost"); }
        return finish(requestId, cost, false);
    }

    @Transactional
    public boolean release(String requestId) {
        return finish(requestId, 0, true);
    }

    private boolean finish(String requestId, long cost, boolean refund) {
        if (bills.finish(requestId, refund ? 3 : 2, cost) == 0) { return false; }
        // Key 限额可能在请求期间改变，补偿也必须回到当初冻结的具体子账户；一次联查同时取回预扣额与升序账户列表。
        var reserved = ledger.reservedSlice(requestId);
        if (reserved.size() < 2 || reserved.size() > 3) {
            throw new IllegalStateException("Invalid reservation ledger");
        }
        long pre = reserved.getFirst().preCharged();
        long delta = pre - cost;
        var ids = new ArrayList<Long>(reserved.size());
        for (var entry : reserved) {
            long id = entry.accountId();
            if (ledger.settle(id, delta, pre, cost) != 1) {
                throw new IllegalStateException("Missing reserved account");
            }
            ids.add(id);
        }
        if (ledger.appendAll(ids, requestId, refund ? "RELEASE" : "SETTLE", delta, -pre) != ids.size()) {
            throw new IllegalStateException("Incomplete settlement ledger");
        }
        if (cost > pre) {
            LOG.warn("Cost exceeded reservation requestId={} reserved={} cost={}", requestId, pre, cost);
        }
        pendingListener.accept(-1L);
        return true;
    }

    public void setPendingListener(LongConsumer listener) {
        this.pendingListener = listener == null ? delta -> {} : listener;
    }

    public long fastPathReservations() { return fastPathReservations.get(); }

    public long slowPathAttempts() { return slowPathAttempts.get(); }

    public long slowPathRebalances() { return slowPathRebalances.get(); }

    @PreDestroy
    void logShardSummary() {
        LOG.info("Charge shard summary; fastPath={} slowPathAttempts={} slowPathRebalances={}",
                fastPathReservations.get(), slowPathAttempts.get(), slowPathRebalances.get());
    }
}
