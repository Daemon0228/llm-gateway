package dev.daemon.gateway.billing;

import dev.daemon.gateway.config.GatewayException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class QuotaAdjustmentService {
    private final LedgerMapper ledger;

    public QuotaAdjustmentService(LedgerMapper ledger) { this.ledger = ledger; }

    @Transactional
    public long adjust(long accountId, int version, long delta, String operator) {
        if (operator == null || operator.isBlank() || operator.codePointCount(0, operator.length()) > 64) {
            throw new IllegalArgumentException("An operator of at most 64 characters is required");
        }
        // 在线计费不递增管理版本，必须在当前余额上加减，避免旧页面覆盖期间发生的扣费。
        if (ledger.adjust(accountId, version, delta) != 1) {
            throw new GatewayException(409, "quota_version_conflict", "Reload the quota account before adjusting it");
        }
        long balance = ledger.balance(accountId);
        ledger.appendAdjustment(accountId, delta, balance, operator);
        return balance;
    }
}
