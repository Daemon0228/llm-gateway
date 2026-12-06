package dev.daemon.gateway.billing;

import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.config.GatewayException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
        for (long id : accounts.keySet()) {
            ledger.append(id, requestId, "RESERVE", -pre, pre, ledger.balance(id));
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
        long pre = bills.preCharged(requestId);
        // Key 限额可能在请求期间改变，补偿也必须回到当初冻结的账户。
        var ids = ledger.reservedAccounts(requestId);
        if (ids.size() < 2 || ids.size() > 3) { throw new IllegalStateException("Invalid reservation ledger"); }
        long delta = pre - cost;
        for (long id : ids) {
            if (ledger.settle(id, delta, pre, cost) != 1) {
                throw new IllegalStateException("Missing reserved account");
            }
            ledger.append(id, requestId, refund ? "RELEASE" : "SETTLE", delta, -pre, ledger.balance(id));
        }
        if (cost > pre) {
            LOG.warn("Cost exceeded reservation requestId={} reserved={} cost={}", requestId, pre, cost);
        }
        return true;
    }
}
