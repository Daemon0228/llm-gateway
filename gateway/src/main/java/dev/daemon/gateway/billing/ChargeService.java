package dev.daemon.gateway.billing;

import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.config.GatewayException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Map;
import java.util.TreeMap;

@Service
public class ChargeService {
    private static final Logger LOG = LoggerFactory.getLogger(ChargeService.class);
    private final LedgerMapper ledger;
    private final BillingMapper bills;

    public ChargeService(LedgerMapper ledger, BillingMapper bills) {
        this.ledger = ledger;
        this.bills = bills;
    }

    @Transactional
    public void reserve(String requestId, TokenPrincipal principal, String model, long pre) {
        if (pre < 0) { throw new IllegalArgumentException("Negative reservation"); }
        var accounts = accountsById(principal);
        for (var account : accounts.entrySet()) {
            if (ledger.reserve(account.getKey(), pre) != 1) {
                String level = account.getValue();
                throw new GatewayException(402, "insufficient_" + level + "_quota",
                        "Insufficient " + level + " quota");
            }
        }
        bills.pending(requestId, principal, model, pre);
        // 已持有全部参与账户的主键行锁，单条 INSERT...SELECT 同时读取本事务最新余额并写完三级流水，缩短热点锁持有窗口。
        if (ledger.appendAll(accounts.keySet(), requestId, "RESERVE", -pre, pre) != accounts.size()) {
            throw new IllegalStateException("Incomplete reservation ledger");
        }
    }

    private Map<Long, String> accountsById(TokenPrincipal principal) {
        // 部门、个人、Key 的创建次序并不固定，所有写入路径统一按主键加锁。
        var accounts = new TreeMap<Long, String>();
        accounts.put(principal.deptAccountId(), "department");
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
        // Key 限额可能在请求期间改变，补偿也必须回到当初冻结的账户；一次联查同时取回预扣额与升序账户列表。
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
        return true;
    }
}
